package com.rentrix.rentrixserver.tenancy;

import com.rentrix.rentrixserver.common.error.ApiException;
import com.rentrix.rentrixserver.common.error.ApiProblem;
import com.rentrix.rentrixserver.common.web.PageResponse;
import com.rentrix.rentrixserver.edit.EditHistory;
import com.rentrix.rentrixserver.edit.EditTarget;
import com.rentrix.rentrixserver.home.HomeRelation;
import com.rentrix.rentrixserver.property.FieldVisibility;
import com.rentrix.rentrixserver.property.Property;
import com.rentrix.rentrixserver.property.PropertyRepository;
import com.rentrix.rentrixserver.property.PropertyStatus;
import com.rentrix.rentrixserver.property.PropertyType;
import com.rentrix.rentrixserver.property.UnclaimedLandlord;
import com.rentrix.rentrixserver.property.dto.CityRef;
import com.rentrix.rentrixserver.rating.RatingRecomputer;
import com.rentrix.rentrixserver.review.Review;
import com.rentrix.rentrixserver.review.ReviewDirection;
import com.rentrix.rentrixserver.review.ReviewRepository;
import com.rentrix.rentrixserver.review.ReviewStatus;
import com.rentrix.rentrixserver.security.AccessTokenService;
import com.rentrix.rentrixserver.security.AuthenticatedUser;
import com.rentrix.rentrixserver.tenancy.dto.CreateTenancyRequest;
import com.rentrix.rentrixserver.tenancy.dto.EndTenancyRequest;
import com.rentrix.rentrixserver.tenancy.dto.PartyRef;
import com.rentrix.rentrixserver.tenancy.dto.TenancyActions;
import com.rentrix.rentrixserver.tenancy.dto.TenancyPropertyRef;
import com.rentrix.rentrixserver.tenancy.dto.TenancyView;
import com.rentrix.rentrixserver.tenancy.dto.UpdateTenancyRequest;
import com.rentrix.rentrixserver.user.PublicNames;
import com.rentrix.rentrixserver.user.Role;
import com.rentrix.rentrixserver.user.User;
import com.rentrix.rentrixserver.user.UserRepository;
import com.rentrix.rentrixserver.user.UserStatus;
import com.rentrix.rentrixserver.verification.ApprovalGuard;
import com.rentrix.rentrixserver.verification.VerificationState;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The tenancy lifecycle (§6): a request by either party, confirmed by the other within 14 days, then ended by
 * either party. Guards at creation and confirmation (D-35): approved verification for the acting side (D-91),
 * email-verified accounts, valid dates, no overlapping tenancy of the same tenant on the same property (D-23), on a
 * whole home no overlap with any other confirmed tenancy (one tenancy at a time; ROOM and PG take flatmates) and
 * at most {@value #MAX_PENDING} pending requests started per user. Decline, cancel and end are never gated (D-91).
 * <p>A landlord names the tenant by email, and the answer never shows whether that email has an account: the
 * landlord sees only a masked email and no tenant until the tenancy is confirmed. An existing, email-verified account
 * with the TENANT role is linked internally so it can confirm or decline from {@code /me/tenancies}; otherwise a
 * single-use invite (§5.12) goes to the email and binds the tenancy to whoever claims it while signed in with that
 * same verified email (D-34). The overlap guard (D-23) for such a request runs at claim and at confirm, against
 * confirmed tenancies only.
 * <p>Visibility: a tenancy is readable by its parties and admins only; anyone else gets {@code 404} (D-60).
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TenancyService {

	/** Time the counterparty has to confirm before the request expires (§6). */
	public static final Duration CONFIRM_WINDOW = Duration.ofDays(14);
	public static final int MAX_PENDING = 5;

	/** States that hold the tenant's dates on a property (overlap guard, D-23). */
	static final Set<TenancyStatus> HOLDS_DATES =
		EnumSet.of(TenancyStatus.PENDING_CONFIRMATION, TenancyStatus.ACTIVE, TenancyStatus.ENDED);
	/** Confirmed by both parties (D-34). */
	public static final List<TenancyStatus> CONFIRMED = List.of(TenancyStatus.ACTIVE, TenancyStatus.ENDED);
	/** States in which the party who added a tenancy may still change or delete it (D-156). */
	static final Set<TenancyStatus> EDITABLE = HOLDS_DATES;

	private static final LocalDate OPEN_END = LocalDate.of(9999, 12, 31);

	private final TenancyRepository tenancies;
	private final RentRecordRepository rentRecords;
	private final InviteTokenRepository invites;
	private final PropertyRepository properties;
	private final UserRepository users;
	private final ApprovalGuard approvals;
	private final TenancyNotifier notifier;
	private final ReviewRepository reviews;
	private final RatingRecomputer ratings;
	private final EditHistory history;
	private final AccessTokenService tokens;
	private final TenantMatcher matcher;
	private final Clock clock;

	// ---------------------------------------------------------------- reads

	public TenancyView get(UUID publicId, AuthenticatedUser caller) {
		User me = currentUser(caller);
		return view(readable(publicId, me, caller), me, caller);
	}

	/** {@code GET /me/tenancies?role=&status=}: the caller's tenancies on either side, or the one named. */
	public PageResponse<TenancyView> mine(AuthenticatedUser caller, TenancyParty role, Set<TenancyStatus> statuses,
		Pageable pageable) {
		User me = currentUser(caller);
		Set<TenancyStatus> filter = statuses == null || statuses.isEmpty() ? EnumSet.allOf(TenancyStatus.class) : statuses;
		Page<Tenancy> page;
		if (role == TenancyParty.LANDLORD) {
			page = tenancies.findByLandlordIdAndStatusIn(me.getId(), filter, pageable);
		} else if (role == TenancyParty.TENANT) {
			page = tenancies.findByTenantIdAndStatusIn(me.getId(), filter, pageable);
		} else {
			page = tenancies.findByPartyAndStatusIn(me.getId(), filter, pageable);
		}
		return PageResponse.of(page, t -> view(t, me, caller));
	}

	// --------------------------------------------------------------- writes

	/** {@code POST /tenancies}: a {@code PENDING_CONFIRMATION} request from the property's landlord or a tenant. */
	@Transactional
	public TenancyView create(CreateTenancyRequest request, AuthenticatedUser caller) {
		return create(request, caller, false);
	}
	
	/**
	 * A tenancy the tenant records themselves through "Add your home" (D-139, D-142): it stands at once, one-sided,
	 * without waiting for the owner; the team verifies it later from the rental agreement (D-142).
	 */
	@Transactional
	public TenancyView recordOwn(CreateTenancyRequest request, AuthenticatedUser caller) {
		return create(request, caller, true);
	}
	
	private TenancyView create(CreateTenancyRequest request, AuthenticatedUser caller, boolean selfRecorded) {
		// The row lock serialises one user's creates, so the pending cap holds under concurrent requests.
		User me = users.lockByPublicId(caller.publicId())
			.filter(user -> user.getDeletedAt() == null)
			.orElseThrow(TenancyService::unauthenticated);
		Property property = properties.findByPublicIdAndDeletedAtIsNull(request.propertyId())
			.filter(p -> p.getStatus().isPublic() || p.getLandlord().getId().equals(me.getId()))
			.orElseThrow(() -> ApiException.notFound("Property"));
		boolean asLandlord = property.getLandlord().getId().equals(me.getId());
		if (asLandlord) {
			return addByOwner(request, me, property, caller);
		}
		// A home a tenant added while its landlord is not on the platform (D-139) has nobody to confirm, and a
		// tenant's own "Add your home" record never waits for the owner (D-142): the period stands at once,
		// one-sided and without the green tick (D-132).
		boolean oneSided = selfRecorded || UnclaimedLandlord.is(property.getLandlord());
		if (request.startDate() == null) {
			throw ApiException.validation(List.of(new ApiProblem.FieldError("startDate", "required",
				"Enter the start date.")));
		}
		requireDates(request.startDate(), request.endDate());
		// The rent may stay unshared only on a tenant's own one-sided record; the other side confirms a real number.
		if (request.initialRentInr() == null && !oneSided) {
			throw ApiException.validation(List.of(new ApiProblem.FieldError("initialRentInr", "required",
				"Enter the monthly rent.")));
		}
		requireRole(me, Role.TENANT);
		if (property.getStatus() != PropertyStatus.PUBLISHED) {
			throw ApiException.rule("property_not_listed", "This home is not listed yet.");
		}
		List<ApiProblem.FieldError> named = new ArrayList<>();
		for (String field : List.of("counterpartyEmail", "counterpartyPhone", "counterpartyName")) {
			String value = switch (field) {
				case "counterpartyEmail" -> request.counterpartyEmail();
				case "counterpartyPhone" -> request.counterpartyPhone();
				default -> request.counterpartyName();
			};
			if (value != null && !value.isBlank()) {
				named.add(new ApiProblem.FieldError(field, "not_allowed",
					"Only the landlord names the other party; the property's landlord confirms your request."));
			}
		}
		if (!named.isEmpty()) {
			throw ApiException.validation(named);
		}
		requireEmailVerified(me);
		approvals.require(me, Role.TENANT);
		if (!oneSided
			&& tenancies.countInitiatedBy(me.getId(), TenancyStatus.PENDING_CONFIRMATION) >= MAX_PENDING) {
			throw ApiException.rule("too_many_pending", "You already have " + MAX_PENDING
				+ " tenancy requests waiting for confirmation. Wait for them or cancel one first.");
		}

		requireHomeFree(property, null, request.startDate(), request.endDate(), me);

		Tenancy tenancy = new Tenancy();
		tenancy.setProperty(property);
		tenancy.setLandlord(property.getLandlord());
		tenancy.setStartDate(request.startDate());
		tenancy.setEndDate(request.endDate());
		tenancy.setInitialRentInr(request.initialRentInr());
		tenancy.setDepositInr(request.depositInr());
		tenancy.setStatus(TenancyStatus.PENDING_CONFIRMATION);
		tenancy.setInitiatedBy(TenancyParty.TENANT);
		tenancy.setTenant(me);
		requireNoOverlap(tenancy, HOLDS_DATES);
		if (oneSided) {
			return startOneSided(tenancy, me, caller);
		}
		Tenancy saved = tenancies.saveAndFlush(tenancy);
		notifier.confirmRequest(saved, saved.getLandlord());
		return view(saved, me, caller);
	}

	/**
	 * The owner adds a tenant (landlord-adds-tenant S3): every field optional, the stay stands at once, one-sided,
	 * "Not verified yet" (LT-1). The typed contact is kept privately and links the tenant's account silently when exactly
	 * one active account has that verified email or phone (LT-3); the answer is the same either way. A contact that
	 * names the tenant of a tenant's own standing record on this home answers {@code 409 tenancy_exists} with that
	 * tenancy, so the owner confirms it instead (LT-8). Dates are optional (LT-12): an undated stay holds no dates,
	 * skips the overlap checks and is {@code ENDED} without an end date when {@code livesThere} is false.
	 */
	private TenancyView addByOwner(CreateTenancyRequest request, User me, Property property,
		AuthenticatedUser caller) {
		requireRole(me, Role.LANDLORD);
		if (!property.getStatus().isPublic()) {
			throw ApiException.rule("property_not_listed",
				"Tenancies can be recorded only on a listing an admin approved.");
		}
		List<ApiProblem.FieldError> errors = new ArrayList<>();
		TenantMatcher.Contact contact = matcher.contact(request.counterpartyName(), request.counterpartyEmail(),
			request.counterpartyPhone(), "counterpartyPhone", errors);
		LocalDate start = request.startDate();
		LocalDate end = request.endDate();
		boolean livesThere = !Boolean.FALSE.equals(request.livesThere());
		ownerDates(start, end, livesThere, errors);
		if (!errors.isEmpty()) {
			throw ApiException.validation(errors);
		}
		if (matcher.isOwn(contact, me)) {
			throw ApiException.rule("invite_self", "You cannot add yourself as the tenant.");
		}
		requireEmailVerified(me);
		approvals.require(me, Role.LANDLORD);
		if (start != null) {
			requireHomeFree(property, null, start, end, me);
		}
		requireNotRecordedByTenant(property, contact);

		Tenancy tenancy = new Tenancy();
		tenancy.setProperty(property);
		tenancy.setLandlord(property.getLandlord());
		tenancy.setStartDate(start);
		tenancy.setEndDate(end);
		tenancy.setInitialRentInr(request.initialRentInr());
		tenancy.setDepositInr(request.depositInr());
		tenancy.setInitiatedBy(TenancyParty.LANDLORD);
		setContact(tenancy, contact);
		boolean ended = end != null || !livesThere;
		tenancy.setStatus(ended ? TenancyStatus.ENDED : TenancyStatus.ACTIVE);
		if (ended) {
			tenancy.setEndedAt(now());
		}
		matcher.match(contact, me).filter(user -> !holdsOverlap(tenancy, user)).ifPresent(tenancy::setTenant);
		Tenancy saved = tenancies.saveAndFlush(tenancy);
		// One side only, like a tenant's own record (D-25): the rent waits for the tenant's confirmation; an undated
		// stay keeps it on initial_rent_inr only until a move-in month is set (LT-12).
		writeFirstRecord(saved, me, RentRecordStatus.PROPOSED);
		if (saved.getTenant() != null) {
			notifier.addedYou(saved, saved.getTenant());
		} else if (saved.getInviteEmail() != null) {
			sendInvite(saved);
		}
		log.info("Tenancy {} added by its owner", saved.getPublicId());
		return view(saved, me, caller);
	}

	/**
	 * The owner's dates (LT-12): both optional; a start date follows the usual rules, an end date needs a start date,
	 * and a dated stay the tenant left ({@code livesThere} false) needs its end date, so no dated stay runs open-ended.
	 */
	private void ownerDates(LocalDate start, LocalDate end, boolean livesThere, List<ApiProblem.FieldError> errors) {
		if (start == null) {
			if (end != null) {
				errors.add(new ApiProblem.FieldError("startDate", "required",
					"Enter the move-in date too, or leave both dates empty."));
			}
			return;
		}
		try {
			requireDates(start, end);
		} catch (ApiException e) {
			errors.addAll(e.getErrors());
			return;
		}
		if (!livesThere && end == null) {
			errors.add(new ApiProblem.FieldError("endDate", "required",
				"Enter the move-out date, or tick \"They still live here\"."));
		}
	}

	/**
	 * LT-8: the typed contact names the tenant of a tenant's own standing record on this home (one-sided, not yet
	 * confirmed): {@code 409 tenancy_exists} with that tenancy, of which the owner is a party, so they confirm it.
	 */
	private void requireNotRecordedByTenant(Property property, TenantMatcher.Contact contact) {
		if (!contact.reachable()) {
			return;
		}
		tenancies.findByPropertyIdAndStatusIn(property.getId(), CONFIRMED).stream()
			.filter(t -> t.getInitiatedBy() == TenancyParty.TENANT && t.getConfirmedAt() == null)
			.filter(t -> matcher.names(contact, t.getTenant()))
			.findFirst()
			.ifPresent(existing -> {
				Map<String, String> conflict = new LinkedHashMap<>();
				conflict.put("tenancyId", existing.getPublicId().toString());
				if (existing.getStartDate() != null) {
					conflict.put("from", YearMonth.from(existing.getStartDate()).toString());
				}
				if (existing.getEndDate() != null) {
					conflict.put("to", YearMonth.from(existing.getEndDate()).toString());
				}
				conflict.put("status", existing.getStatus().name());
				throw ApiException.tenancyExists("This tenant already recorded their stay at this home. Confirm it "
					+ "instead of adding it again.", conflict);
			});
	}

	/** A silent match never links a tenant who already holds overlapping dates on the home (D-23). */
	private boolean holdsOverlap(Tenancy tenancy, User tenant) {
		if (tenancy.getStartDate() == null) {
			return false;
		}
		return !tenancies.lockOverlapping(tenancy.getProperty().getId(), tenant.getId(), -1L, HOLDS_DATES,
			tenancy.getStartDate(), tenancy.getEndDate() == null ? OPEN_END : tenancy.getEndDate()).isEmpty();
	}

	private static void setContact(Tenancy tenancy, TenantMatcher.Contact contact) {
		tenancy.setTenantName(contact.name());
		tenancy.setInviteEmail(contact.email());
		tenancy.setInvitePhoneHmac(contact.phoneHmac());
		tenancy.setInvitePhoneLast4(contact.phoneLast4());
	}

	/** The contact did its job once the tenant stands behind the stay, or goes with the owner's account (LT-2, LT-10). */
	private static void clearContact(Tenancy tenancy) {
		setContact(tenancy, TenantMatcher.Contact.NONE);
	}

	/** A single-use emailed link to the typed address (§5.12); the claim links whoever signs in with it. */
	private void sendInvite(Tenancy tenancy) {
		String raw = InviteTokens.newToken();
		InviteToken invite = new InviteToken();
		invite.setTenancy(tenancy);
		invite.setTokenHash(InviteTokens.hash(raw));
		invite.setEmail(tenancy.getInviteEmail());
		invite.setExpiresAt(now().plus(CONFIRM_WINDOW));
		invites.save(invite);
		notifier.invite(tenancy, raw);
	}

	/** The starting rent as a rent record from the move-in month; none while the rent or the start date is missing. */
	private void writeFirstRecord(Tenancy tenancy, User addedBy, RentRecordStatus status) {
		if (tenancy.getInitialRentInr() == null || tenancy.getStartDate() == null) {
			return;
		}
		RentRecord first = new RentRecord();
		first.setTenancy(tenancy);
		first.setEffectiveFrom(tenancy.getStartDate().withDayOfMonth(1));
		first.setMonthlyRentInr(tenancy.getInitialRentInr());
		first.setAddedBy(addedBy);
		first.setStatus(status);
		rentRecords.save(first);
	}

	/**
	 * {@code POST /tenancy-invites/claim}: binds a landlord's invite to the caller, whose verified email must equal
	 * the invited one (D-34). The caller then confirms or declines like any counterparty. Since S3 an owner's stay
	 * stands at once (LT-1), so the claim also takes a one-sided {@code ACTIVE}/{@code ENDED} owner stay with no tenant
	 * yet, invites sent before S3 included; never one where someone answered "Not me" (LT-4).
	 */
	@Transactional
	public TenancyView claim(String rawToken, AuthenticatedUser caller) {
		User me = currentUser(caller);
		InviteToken invite = invites.findByTokenHash(InviteTokens.hash(rawToken.trim()))
			.filter(i -> i.getUsedAt() == null && i.getExpiresAt().isAfter(now()))
			.orElseThrow(() -> ApiException.notFound("Invite"));
		if (me.getEmailVerifiedAt() == null || !invite.getEmail().equals(normaliseEmail(me.getEmail()))) {
			throw new ApiException(HttpStatus.FORBIDDEN, "invite_email_mismatch",
				"This invite was sent to another email address. Sign in with that Google account.");
		}
		Tenancy tenancy = tenancies.lockById(invite.getTenancy().getId())
			.orElseThrow(() -> ApiException.notFound("Invite"));
		boolean openOwnerStay = CONFIRMED.contains(tenancy.getStatus()) && tenancy.getConfirmedAt() == null
			&& tenancy.getInitiatedBy() == TenancyParty.LANDLORD;
		if (tenancy.getStatus() != TenancyStatus.PENDING_CONFIRMATION && !openOwnerStay || tenancy.getTenant() != null
			|| tenancy.getLinkRefusedBy() != null || tenancy.getLandlord().getId().equals(me.getId())) {
			throw ApiException.conflict("invalid_transition", "This invite is no longer open.");
		}
		if (tenancy.getStatus() == TenancyStatus.PENDING_CONFIRMATION) {
			requireRole(me, Role.TENANT);
		}
		tenancy.setTenant(me);
		if (tenancy.getStartDate() != null) {
			requireNoOverlap(tenancy, CONFIRMED);
		}
		linkWaitingReviews(tenancy);
		invite.setUsedAt(now());
		invites.save(invite);
		return view(tenancies.saveAndFlush(tenancy), me, caller);
	}

	/**
	 * {@code POST /tenancies/{id}/confirm}: the counterparty confirms → {@code ACTIVE}, or {@code ENDED} when the
	 * request carries an end date (D-34). The initial rent becomes the first {@code CONFIRMED} rent record (D-25).
	 * On a one-sided stay that already stands (an owner's add, LT-1, or a tenant's own record, D-142) the other party
	 * backs it instead: "Yes, I rented it" or "Owner confirmed" (LT-8). That sets {@code confirmedAt} and keeps the
	 * status, an undated stay's {@code ENDED} included (LT-12); a tenant who confirms gets the TENANT role, and the
	 * owner's typed contact is cleared, its purpose done (LT-2).
	 */
	@Transactional
	public TenancyView confirm(UUID publicId, AuthenticatedUser caller) {
		User me = currentUser(caller);
		Tenancy tenancy = writable(publicId, me, caller);
		if (CONFIRMED.contains(tenancy.getStatus()) && tenancy.getConfirmedAt() == null) {
			return back(tenancy, me, caller);
		}
		requirePending(tenancy, "confirmed");
		requireCounterparty(tenancy, me);
		requireEmailVerified(me);
		approvals.require(me, roleOf(sideOf(tenancy, me)));
		requireNoOverlap(tenancy, CONFIRMED);
		requireHomeFree(tenancy.getProperty(), tenancy.getId(), tenancy.getStartDate(), tenancy.getEndDate(), me);
		Instant now = now();
		tenancy.setStatus(tenancy.getEndDate() == null ? TenancyStatus.ACTIVE : TenancyStatus.ENDED);
		tenancy.setConfirmedAt(now);
		tenancy.setEvidenceLevel(EvidenceLevel.MUTUAL);
		if (tenancy.getEndDate() != null) {
			tenancy.setEndedAt(now);
		}
		Tenancy saved = tenancies.saveAndFlush(tenancy);
		writeFirstRecord(saved, initiator(saved), RentRecordStatus.CONFIRMED);
		notifier.confirmed(saved, initiator(saved));
		return view(saved, me, caller);
	}

	/** The other party backs a one-sided stay that already stands (LT-1, LT-8); see {@link #confirm}. */
	private TenancyView back(Tenancy tenancy, User me, AuthenticatedUser caller) {
		requireCounterparty(tenancy, me);
		requireEmailVerified(me);
		TenancyParty side = sideOf(tenancy, me);
		boolean newRole = side == TenancyParty.TENANT && me.getRoles().add(Role.TENANT);
		approvals.require(me, roleOf(side));
		if (tenancy.getStartDate() != null) {
			requireNoOverlap(tenancy, CONFIRMED);
			// Once both sides back it, a tenant's own record holds the whole home's dates too (D-23, D-142).
			requireHomeFree(tenancy.getProperty(), tenancy.getId(), tenancy.getStartDate(), tenancy.getEndDate(), me);
		}
		tenancy.setConfirmedAt(now());
		tenancy.setEvidenceLevel(EvidenceLevel.MUTUAL);
		if (tenancy.getInitiatedBy() == TenancyParty.LANDLORD) {
			clearContact(tenancy);
		}
		closeInvites(tenancy);
		Tenancy saved = tenancies.saveAndFlush(tenancy);
		// The starting rent the other side proposed is now confirmed by both (D-25).
		List<RentRecord> starting = rentRecords.findByTenancyIdOrderByEffectiveFromAsc(saved.getId()).stream()
			.filter(RentRecordService::starting).toList();
		if (starting.isEmpty()) {
			writeFirstRecord(saved, initiator(saved), RentRecordStatus.CONFIRMED);
		}
		starting.stream()
			.filter(r -> r.getStatus() == RentRecordStatus.PROPOSED && !r.getAddedBy().getId().equals(me.getId()))
			.findFirst()
			.ifPresent(first -> {
				first.setStatus(RentRecordStatus.CONFIRMED);
				rentRecords.save(first);
			});
		if (newRole) {
			users.saveAndFlush(me);
		}
		notifier.confirmed(saved, initiator(saved));
		log.info("Tenancy {} confirmed by the other side", saved.getPublicId());
		TenancyView view = view(saved, me, caller);
		return newRole ? view.withAccessToken(tokens.issue(me.getPublicId(), me.getRoles())) : view;
	}

	/**
	 * {@code POST /tenancies/{id}/not-me} (LT-4): the tenant an owner's add linked by its typed contact says it is not
	 * them. Unlinked at once and never gated; {@code link_refused_by} freezes the contact and stops every later match
	 * and invite claim on this stay. The owner's review of them on it loses its subject and waits again, unpublished;
	 * their own reviews on it are withdrawn. The owner sees "Not linked yet", as for no match (§5).
	 */
	@Transactional
	public TenancyView notMe(UUID publicId, AuthenticatedUser caller) {
		User me = currentUser(caller);
		Tenancy tenancy = writable(publicId, me, caller);
		if (!canSayNotMe(tenancy, me)) {
			throw ApiException.conflict("invalid_transition", "Only a stay an owner added for you, that you have not "
				+ "confirmed, can be answered with \"Not me\".");
		}
		Instant now = now();
		for (Review review : reviews.findByTenancyId(tenancy.getId())) {
			if (review.getDirection() == ReviewDirection.LANDLORD_TO_TENANT) {
				unlinkReview(review);
			} else if (review.getAuthor().getId().equals(me.getId()) && review.getStatus() != ReviewStatus.WITHDRAWN) {
				review.setStatus(ReviewStatus.WITHDRAWN);
				review.setDeletedAt(now);
				reviews.saveAndFlush(review);
				ratings.reviewChanged(review);
			}
		}
		tenancy.setTenant(null);
		tenancy.setLinkRefusedBy(me);
		closeInvites(tenancy);
		tenancies.saveAndFlush(tenancy);
		log.info("Tenancy {} unlinked: the linked account answered Not me", tenancy.getPublicId());
		return view(tenancy, me, caller);
	}

	/** LT-4: a stay the owner started, linked to {@code me} by its contact, not confirmed by them and without the tick. */
	private static boolean canSayNotMe(Tenancy tenancy, User me) {
		return sideOf(tenancy, me) == TenancyParty.TENANT && tenancy.getInitiatedBy() == TenancyParty.LANDLORD
			&& tenancy.getConfirmedAt() == null && CONFIRMED.contains(tenancy.getStatus())
			&& VerificationState.of(tenancy.getVerificationStatus()) != VerificationState.VERIFIED;
	}

	/**
	 * The owner's review of a tenant who is no longer linked (LT-4, LT-9) waits again with no subject: it leaves the
	 * tenant's aggregate first, then loses its subject.
	 */
	private void unlinkReview(Review review) {
		if (review.getStatus() == ReviewStatus.PUBLISHED) {
			review.setStatus(ReviewStatus.AWAITING_REVEAL);
			review.setPublishedAt(null);
			reviews.saveAndFlush(review);
			ratings.reviewChanged(review);
		}
		review.setSubjectUser(null);
		reviews.saveAndFlush(review);
	}

	/** A newly linked tenant becomes the subject of the owner's review of them on this stay (LT-5). */
	private void linkWaitingReviews(Tenancy tenancy) {
		reviews.findByTenancyIdAndDirection(tenancy.getId(), ReviewDirection.LANDLORD_TO_TENANT)
			.filter(review -> review.getSubjectUser() == null)
			.ifPresent(review -> {
				review.setSubjectUser(tenancy.getTenant());
				reviews.save(review);
			});
	}

	/**
	 * A one-sided tenant period (D-139, D-142): {@code ACTIVE}, or {@code ENDED} with an end date, at once and
	 * without {@code confirmedAt}; the initial rent is a {@code PROPOSED} record (one side only, D-25). Owner
	 * confirmation is optional and not asked for; a real landlord is only told the record exists.
	 */
	private TenancyView startOneSided(Tenancy tenancy, User me, AuthenticatedUser caller) {
		Instant now = now();
		tenancy.setStatus(tenancy.getEndDate() == null ? TenancyStatus.ACTIVE : TenancyStatus.ENDED);
		if (tenancy.getEndDate() != null) {
			tenancy.setEndedAt(now);
		}
		Tenancy saved = tenancies.saveAndFlush(tenancy);
		// A rent the tenant did not share has no record: the home's rent history simply has no entry for it.
		writeFirstRecord(saved, me, RentRecordStatus.PROPOSED);
		notifier.recordedByTenant(saved, saved.getLandlord());
		return view(saved, me, caller);
	}

	/** {@code POST /tenancies/{id}/decline}: the counterparty refuses; never gated (D-91). */
	@Transactional
	public TenancyView decline(UUID publicId, String reason, AuthenticatedUser caller) {
		User me = currentUser(caller);
		Tenancy tenancy = writable(publicId, me, caller);
		requirePending(tenancy, "declined");
		requireCounterparty(tenancy, me);
		tenancy.setStatus(TenancyStatus.DECLINED);
		tenancy.setDeclineReason(reason == null || reason.isBlank() ? null : reason.trim());
		Tenancy saved = tenancies.saveAndFlush(tenancy);
		notifier.declined(saved, initiator(saved));
		return view(saved, me, caller);
	}

	/** {@code POST /tenancies/{id}/cancel}: the initiator withdraws a pending request; never gated (D-91). */
	@Transactional
	public TenancyView cancel(UUID publicId, AuthenticatedUser caller) {
		User me = currentUser(caller);
		Tenancy tenancy = writable(publicId, me, caller);
		requirePending(tenancy, "cancelled");
		if (sideOf(tenancy, me) != tenancy.getInitiatedBy()) {
			throw new ApiException(HttpStatus.FORBIDDEN, "not_initiator",
				"Only the party who sent the request can cancel it.");
		}
		tenancy.setStatus(TenancyStatus.CANCELLED);
		closeInvites(tenancy);
		return view(tenancies.saveAndFlush(tenancy), me, caller);
	}

	/**
	 * {@code POST /tenancies/{id}/end}: either party (or an admin) sets the last day of an {@code ACTIVE} tenancy;
	 * not gated (D-91). The other party is told and can dispute it by reporting the tenancy (D-36). An undated stay
	 * (LT-12) skips the {@code before_start} check: the end date must only not be in the future.
	 */
	@Transactional
	public TenancyView end(UUID publicId, EndTenancyRequest request, AuthenticatedUser caller) {
		User me = currentUser(caller);
		Tenancy tenancy = writable(publicId, me, caller);
		if (tenancy.getStatus() != TenancyStatus.ACTIVE) {
			throw ApiException.conflict("invalid_transition", "A " + tenancy.getStatus() + " tenancy cannot be ended.");
		}
		LocalDate endDate = request.endDate();
		List<ApiProblem.FieldError> errors = new ArrayList<>();
		if (endDate.isAfter(today())) {
			errors.add(new ApiProblem.FieldError("endDate", "not_in_future", "The end date cannot be in the future."));
		} else if (tenancy.getStartDate() != null && endDate.isBefore(tenancy.getStartDate())) {
			errors.add(new ApiProblem.FieldError("endDate", "before_start", "The end date is before the start date."));
		} else {
			rentRecords.findByTenancyIdOrderByEffectiveFromAsc(tenancy.getId()).stream()
				.filter(r -> r.getStatus() != RentRecordStatus.DISPUTED)
				.map(RentRecord::getEffectiveFrom)
				.max(Comparator.naturalOrder())
				.filter(last -> endDate.isBefore(last))
				.ifPresent(last -> errors.add(new ApiProblem.FieldError("endDate", "before_rent_record",
					"A rent record starts on " + last + ", after this end date.")));
		}
		if (!errors.isEmpty()) {
			throw ApiException.validation(errors);
		}
		tenancy.setEndDate(endDate);
		tenancy.setDepositRefundedInr(request.depositRefundedInr());
		tenancy.setStatus(TenancyStatus.ENDED);
		tenancy.setEndedAt(now());
		Tenancy saved = tenancies.saveAndFlush(tenancy);
		TenancyParty side = sideOf(saved, me);
		if (side != null) {
			User other = side == TenancyParty.LANDLORD ? saved.getTenant() : saved.getLandlord();
			notifier.ended(saved, other);
		} else {
			notifier.ended(saved, saved.getLandlord());
			notifier.ended(saved, saved.getTenant());
		}
		return view(saved, me, caller);
	}

	/**
	 * {@code PATCH /tenancies/{id}}: the party who added the tenancy corrects its period, rent or deposit (D-156). The
	 * same date, rent and overlap rules as on create apply; rent records must still fit the new period, and the first
	 * one (the starting rent) follows the new start month and rent. An edit of a tenancy with the team's tick (or a
	 * rejection) puts it back to {@code UNVERIFIED}, so it returns to the admin queue (D-134); every changed field is
	 * kept in the edit history for admins.
	 * <p>An owner's add (S3): the dates may stay empty (LT-12), and an undated stay that has ended stays {@code ENDED};
	 * a start date on it needs an end date too. {@code tenant} changes the private label and contact (LT-9): a changed
	 * email or phone drops an unconfirmed link and matches again, and answers {@code 422 tenant_confirmed} once the
	 * tenant confirmed or {@code 422 contact_frozen} once someone answered "Not me".
	 */
	@Transactional
	public TenancyView update(UUID publicId, UpdateTenancyRequest request, AuthenticatedUser caller) {
		User me = currentUser(caller);
		Tenancy tenancy = writable(publicId, me, caller);
		TenancyParty side = requireCreator(tenancy, me);
		boolean ownRecord = tenancy.getInitiatedBy() == TenancyParty.TENANT && !mutual(tenancy);
		boolean ownerAdd = tenancy.getInitiatedBy() == TenancyParty.LANDLORD;
		HomeRelation relation = side == TenancyParty.TENANT ? HomeRelation.RENT : HomeRelation.OWN;
		if (request.relation() != null && request.relation() != relation) {
			return switchToOwn(tenancy, side, ownRecord, me, caller);
		}
		LocalDate start = request.startDate();
		LocalDate end = request.endDate();
		List<ApiProblem.FieldError> errors = new ArrayList<>();
		// An undated stay that has ended (LT-12) keeps ENDED; once dated, it needs its end date like any stay.
		boolean endedUndated = tenancy.getStatus() == TenancyStatus.ENDED && tenancy.getStartDate() == null
			&& tenancy.getEndDate() == null;
		if (ownerAdd) {
			ownerDates(start, end, !endedUndated, errors);
		} else if (start == null) {
			errors.add(new ApiProblem.FieldError("startDate", "required", "Enter the start date."));
		} else {
			requireDates(start, end);
		}
		if (request.initialRentInr() == null && !ownRecord && !ownerAdd) {
			errors.add(new ApiProblem.FieldError("initialRentInr", "required", "Enter the monthly rent."));
		}
		TenantMatcher.Contact contact = null;
		if (request.tenant() != null && ownerAdd) {
			// A field left out keeps its value (the owner sees only the masked contact); a blank one clears it.
			UpdateTenancyRequest.TenantContact typed = request.tenant();
			contact = matcher.contact(typed.name() == null ? tenancy.getTenantName() : typed.name(),
				typed.email() == null ? tenancy.getInviteEmail() : typed.email(), typed.phone(), "tenant.phone", errors);
			if (typed.phone() == null) {
				contact = new TenantMatcher.Contact(contact.name(), contact.email(), tenancy.getInvitePhoneHmac(),
					tenancy.getInvitePhoneLast4());
			}
		}
		if (!errors.isEmpty()) {
			throw ApiException.validation(errors);
		}
		if (start == null && tenancy.getStartDate() == null && tenancy.getStatus() == TenancyStatus.ENDED) {
			end = tenancy.getEndDate();
		}
		boolean contactChanged = contact != null && (!Objects.equals(contact.email(), tenancy.getInviteEmail())
			|| !Objects.equals(contact.phoneHmac(), tenancy.getInvitePhoneHmac()));
		if (contactChanged) {
			if (tenancy.getConfirmedAt() != null) {
				throw ApiException.rule("tenant_confirmed",
					"The tenant confirmed this stay, so their email and phone can no longer be changed.");
			}
			if (tenancy.getLinkRefusedBy() != null) {
				throw ApiException.rule("contact_frozen", "This stay's contact can no longer be changed. To add the "
					+ "tenant with another email or phone, delete this stay and add a new one.");
			}
			if (matcher.isOwn(contact, me)) {
				throw ApiException.rule("invite_self", "You cannot add yourself as the tenant.");
			}
		}
		approvals.require(me, roleOf(side));

		List<RentRecord> records = rentRecords.findByTenancyIdOrderByEffectiveFromAsc(tenancy.getId());
		RentRecord first = records.stream()
			.filter(r -> r.getStatus() != RentRecordStatus.DISPUTED && RentRecordService.starting(r))
			.findFirst().orElse(null);
		requireRecordsFit(records, first, start, end, request.initialRentInr() != null);

		EditHistory.Changes changes = new EditHistory.Changes()
			.field("startDate", tenancy.getStartDate(), start)
			.field("endDate", tenancy.getEndDate(), end)
			.field("initialRentInr", tenancy.getInitialRentInr(), request.initialRentInr())
			.field("depositInr", tenancy.getDepositInr(), request.depositInr());
		if (contact != null) {
			// Admins see the change, masked like the owner sees it; the contact itself stays out of the history.
			changes.field("tenantName", tenancy.getTenantName(), contact.name())
				.field("tenantEmail", maskEmail(tenancy.getInviteEmail()), maskEmail(contact.email()))
				.field("tenantPhone", TenantMatcher.Contact.maskPhone(tenancy.getInvitePhoneLast4()),
					TenantMatcher.Contact.maskPhone(contact.phoneLast4()));
		}
		if (changes.isEmpty()) {
			return view(tenancy, me, caller);
		}
		tenancy.setStartDate(start);
		tenancy.setEndDate(end);
		tenancy.setInitialRentInr(request.initialRentInr());
		tenancy.setDepositInr(request.depositInr());
		if (contact != null) {
			tenancy.setTenantName(contact.name());
		}
		if (contactChanged) {
			relink(tenancy, contact, me);
		}
		if (tenancy.getTenant() != null && start != null) {
			requireNoOverlap(tenancy, HOLDS_DATES);
		}
		if (start != null) {
			requireHomeFree(tenancy.getProperty(), tenancy.getId(), start, end, me);
		}
		if (CONFIRMED.contains(tenancy.getStatus())) {
			boolean ended = end != null || start == null && tenancy.getStatus() == TenancyStatus.ENDED;
			tenancy.setStatus(ended ? TenancyStatus.ENDED : TenancyStatus.ACTIVE);
			tenancy.setEndedAt(ended ? Optional.ofNullable(tenancy.getEndedAt()).orElse(now()) : null);
			syncFirstRecord(tenancy, first, me);
		}
		boolean wasVerified = unverify(tenancy);
		history.edited(me, EditTarget.TENANCY, tenancy.getId(), tenancy.getPublicId(), wasVerified, changes);
		log.info("Tenancy {} edited by its creator {}", tenancy.getPublicId(), me.getPublicId());
		return view(tenancies.saveAndFlush(tenancy), me, caller);
	}

	/**
	 * LT-9: a new email or phone on an owner's add drops the unconfirmed link and the open invites, then matches again
	 * silently, or sends a new invite to a new email with no account.
	 */
	private void relink(Tenancy tenancy, TenantMatcher.Contact contact, User owner) {
		boolean emailChanged = !Objects.equals(contact.email(), tenancy.getInviteEmail());
		setContact(tenancy, new TenantMatcher.Contact(tenancy.getTenantName(), contact.email(), contact.phoneHmac(),
			contact.phoneLast4()));
		closeInvites(tenancy);
		if (tenancy.getTenant() != null) {
			reviews.findByTenancyId(tenancy.getId()).forEach(review -> {
				if (review.getDirection() == ReviewDirection.LANDLORD_TO_TENANT) {
					unlinkReview(review);
				}
			});
			tenancy.setTenant(null);
		}
		matcher.match(contact, owner).filter(user -> !holdsOverlap(tenancy, user)).ifPresent(tenancy::setTenant);
		if (tenancy.getTenant() != null) {
			linkWaitingReviews(tenancy);
			notifier.addedYou(tenancy, tenancy.getTenant());
		} else if (emailChanged && tenancy.getInviteEmail() != null) {
			sendInvite(tenancy);
		}
	}

	/**
	 * "I own it" instead of "I rent it" (D-156): on a tenant's own record of a home they added, whose owner is not on the
	 * platform, the home becomes the caller's (as if they had added it as its owner) and the tenancy is cancelled like a
	 * delete. Both lose the team's tick and go back to the admin queue. Any other role change needs the team.
	 */
	private TenancyView switchToOwn(Tenancy tenancy, TenancyParty side, boolean ownRecord, User me,
		AuthenticatedUser caller) {
		if (side == TenancyParty.LANDLORD) {
			throw ApiException.rule("role_change_not_allowed",
				"Switching this home from owning to renting needs our team. Ask our team to change this.");
		}
		Property property = tenancy.getProperty();
		boolean addedByMe = property.getAddedBy() != null && property.getAddedBy().getId().equals(me.getId());
		if (!ownRecord || !addedByMe || !UnclaimedLandlord.is(property.getLandlord()) || othersOnHome(property, me)) {
			throw ApiException.rule("role_change_not_allowed",
				"Only a home you added yourself, with nobody else's records on it, can switch from renting to owning. "
					+ "Ask our team to change this.");
		}
		approvals.require(me, Role.LANDLORD);
		boolean newRole = me.getRoles().add(Role.LANDLORD);
		boolean homeWasVerified = VerificationState.of(property.getVerificationStatus()) == VerificationState.VERIFIED;
		property.setLandlord(me);
		property.setAddedBy(null);
		property.setUnitLabelVisibility(FieldVisibility.MASKED);
		property.setVerificationStatus(VerificationState.UNVERIFIED);
		properties.saveAndFlush(property);
		EditHistory.Changes role = new EditHistory.Changes().field("relation", HomeRelation.RENT, HomeRelation.OWN);
		history.edited(me, EditTarget.PROPERTY, property.getId(), property.getPublicId(), homeWasVerified, role);
		boolean wasVerified = unverify(tenancy);
		history.edited(me, EditTarget.TENANCY, tenancy.getId(), tenancy.getPublicId(), wasVerified, role);
		remove(tenancy, me);
		if (newRole) {
			users.saveAndFlush(me);
		}
		log.info("Tenancy {} switched to owning its home by {}", tenancy.getPublicId(), me.getPublicId());
		TenancyView view = view(tenancy, me, caller);
		return newRole ? view.withAccessToken(tokens.issue(me.getPublicId(), me.getRoles())) : view;
	}

	/**
	 * {@code DELETE /tenancies/{id}}: the party who added the tenancy removes it (D-156). It becomes {@code CANCELLED},
	 * so it leaves the rent history and the admin queue, and the creator's own reviews on it are withdrawn. Refused
	 * once the other side confirmed it or wrote a review on it, since that would remove their record too.
	 */
	@Transactional
	public void delete(UUID publicId, AuthenticatedUser caller) {
		User me = currentUser(caller);
		Tenancy tenancy = writable(publicId, me, caller);
		requireCreator(tenancy, me);
		remove(tenancy, me);
	}

	/**
	 * Removes every tenancy the caller added on a home they are deleting (D-156); called by the home delete, which
	 * has already checked that nobody else has records there.
	 */
	@Transactional
	public void deleteOwnOnHome(Property property, User me) {
		for (Tenancy tenancy : tenancies.findByPropertyIdAndStatusIn(property.getId(), List.copyOf(EDITABLE))) {
			if (sideOf(tenancy, me) == tenancy.getInitiatedBy()) {
				remove(tenancy, me);
			}
		}
	}

	/**
	 * Whether anyone other than {@code me} has a standing tenancy on the home (as tenant, invitee or real landlord):
	 * then the home's address is theirs too and its creator cannot move or delete it (D-156).
	 */
	public boolean othersOnHome(Property property, User me) {
		return tenancies.findByPropertyIdAndStatusIn(property.getId(), List.copyOf(HOLDS_DATES)).stream()
			.anyMatch(t -> (t.getTenant() == null ? t.getInviteEmail() != null : !t.getTenant().getId().equals(me.getId()))
				|| !t.getLandlord().getId().equals(me.getId()) && !UnclaimedLandlord.is(t.getLandlord()));
	}

	private void remove(Tenancy tenancy, User me) {
		if (tenancy.getConfirmedAt() != null) {
			throw ApiException.conflict("confirmed_by_other_side",
				"The other side confirmed this tenancy, so it cannot be deleted. Edit it, or ask our team to remove it.");
		}
		List<Review> written = reviews.findByTenancyId(tenancy.getId()).stream()
			.filter(r -> r.getDeletedAt() == null && r.getStatus() != ReviewStatus.WITHDRAWN)
			.toList();
		List<Review> theirs = written.stream().filter(r -> !r.getAuthor().getId().equals(me.getId())).toList();
		// D-175: a tenant never learns that the owner reviewed them, so that refusal does not name a review.
		if (!theirs.isEmpty() && theirs.stream().allMatch(r -> r.getDirection() == ReviewDirection.LANDLORD_TO_TENANT)) {
			throw ApiException.conflict("owner_has_records",
				"The owner keeps this tenancy on their side too, so it cannot be deleted. Edit it, or ask our team to "
					+ "remove it.");
		}
		if (!theirs.isEmpty()) {
			throw ApiException.conflict("tenancy_has_reviews",
				"The other side reviewed this tenancy, so it cannot be deleted. Edit it, or ask our team to remove it.");
		}
		Instant now = now();
		for (Review review : written) {
			review.setStatus(ReviewStatus.WITHDRAWN);
			review.setDeletedAt(now);
			reviews.saveAndFlush(review);
			ratings.reviewChanged(review);
		}
		boolean wasVerified = VerificationState.of(tenancy.getVerificationStatus()) == VerificationState.VERIFIED;
		tenancy.setStatus(TenancyStatus.CANCELLED);
		closeInvites(tenancy);
		tenancies.saveAndFlush(tenancy);
		history.deleted(me, EditTarget.TENANCY, tenancy.getId(), tenancy.getPublicId(), wasVerified, "tenancy",
			(tenancy.getStartDate() == null ? "Dates not given"
				: tenancy.getStartDate() + " to " + (tenancy.getEndDate() == null ? "now" : tenancy.getEndDate()))
				+ (tenancy.getInitialRentInr() == null ? "" : ", rent " + tenancy.getInitialRentInr()));
		log.info("Tenancy {} deleted by its creator {}", tenancy.getPublicId(), me.getPublicId());
	}

	/**
	 * An owner's change takes the team's decision away (D-134, D-156): a ticked or rejected tenancy reads
	 * {@code UNVERIFIED} again and is back in the admin queue. Returns whether it had the tick.
	 */
	public static boolean unverify(Tenancy tenancy) {
		VerificationState state = VerificationState.of(tenancy.getVerificationStatus());
		if (state != VerificationState.UNVERIFIED) {
			tenancy.setVerificationStatus(VerificationState.UNVERIFIED);
			tenancy.setVerificationDecidedBy(null);
			tenancy.setVerificationDecidedAt(null);
			tenancy.setVerificationReason(null);
		}
		return state == VerificationState.VERIFIED;
	}

	/** Only the party who added the tenancy changes or deletes it (D-156), and only while it stands. */
	TenancyParty requireCreator(Tenancy tenancy, User me) {
		TenancyParty side = sideOf(tenancy, me);
		if (side == null || side != tenancy.getInitiatedBy()) {
			throw new ApiException(HttpStatus.FORBIDDEN, "not_creator",
				"Only the person who added this tenancy can change or delete it.");
		}
		if (!EDITABLE.contains(tenancy.getStatus())) {
			throw ApiException.conflict("invalid_transition",
				"A " + tenancy.getStatus() + " tenancy cannot be changed.");
		}
		return side;
	}

	/**
	 * Every rent record other than the starting one must stay inside the new period, one per month: none may start
	 * before the new start month, nor in it while the tenancy has a starting rent ({@code startingRent}).
	 */
	private void requireRecordsFit(List<RentRecord> records, RentRecord first, LocalDate start, LocalDate end,
		boolean startingRent) {
		List<ApiProblem.FieldError> errors = new ArrayList<>();
		if (start == null) {
			// An undated stay keeps no rent record but the starting one, which goes with the date (LT-12).
			if (records.stream().anyMatch(r -> r != first && r.getStatus() != RentRecordStatus.DISPUTED)) {
				throw ApiException.validation(List.of(new ApiProblem.FieldError("startDate", "required",
					"This stay has rent changes, so it needs its move-in date.")));
			}
			return;
		}
		LocalDate startMonth = start.withDayOfMonth(1);
		for (RentRecord record : records) {
			if (record == first || record.getStatus() == RentRecordStatus.DISPUTED) {
				continue;
			}
			LocalDate month = record.getEffectiveFrom();
			if (month.isBefore(startMonth) || startingRent && month.equals(startMonth)) {
				errors.add(new ApiProblem.FieldError("startDate", "after_rent_record",
					"A rent change starts in " + YearMonth.from(month) + "; move in before that month or edit that record."));
				break;
			}
		}
		if (end != null) {
			records.stream()
				.filter(r -> r != first && r.getStatus() != RentRecordStatus.DISPUTED)
				.map(RentRecord::getEffectiveFrom)
				.max(Comparator.naturalOrder())
				.filter(end::isBefore)
				.ifPresent(last -> errors.add(new ApiProblem.FieldError("endDate", "before_rent_record",
					"A rent record starts on " + last + ", after this end date.")));
		}
		if (!errors.isEmpty()) {
			throw ApiException.validation(errors);
		}
	}

	/**
	 * The starting rent record follows the tenancy's start month and rent; a rent left out has none (D-142), nor has an
	 * undated stay, whose rent stays on {@code initial_rent_inr} until a move-in month is set (LT-12).
	 */
	private void syncFirstRecord(Tenancy tenancy, RentRecord first, User me) {
		Long rent = tenancy.getInitialRentInr();
		if (rent == null || tenancy.getStartDate() == null) {
			if (first != null) {
				history.deleted(me, EditTarget.TENANCY, tenancy.getId(), tenancy.getPublicId(),
					VerificationState.of(tenancy.getVerificationStatus()) == VerificationState.VERIFIED,
					"rent from " + YearMonth.from(first.getEffectiveFrom()), "rent " + first.getMonthlyRentInr());
				rentRecords.delete(first);
			}
			return;
		}
		if (first == null) {
			first = new RentRecord();
			first.setTenancy(tenancy);
			first.setAddedBy(me);
			first.setStatus(RentRecordStatus.PROPOSED);
		} else if (first.getStatus() == RentRecordStatus.CONFIRMED && first.getMonthlyRentInr() != rent) {
			// The other side confirmed another amount; the new one waits for them again (D-25).
			first.setStatus(RentRecordStatus.PROPOSED);
		}
		first.setEffectiveFrom(tenancy.getStartDate().withDayOfMonth(1));
		first.setMonthlyRentInr(rent);
		rentRecords.save(first);
	}

	/** Pending requests past their 14-day window become {@code EXPIRED} (§6); run by {@link TenancyExpiryJob}. */
	@Transactional
	public int expirePending() {
		Instant cutoff = now().minus(CONFIRM_WINDOW);
		int expired = 0;
		for (UUID id : tenancies.findPublicIdsByStatusAndCreatedAtBefore(TenancyStatus.PENDING_CONFIRMATION, cutoff)) {
			Tenancy tenancy = tenancies.lockByPublicId(id).orElse(null);
			if (tenancy == null || tenancy.getStatus() != TenancyStatus.PENDING_CONFIRMATION
				|| !tenancy.getCreatedAt().isBefore(cutoff)) {
				continue;
			}
			tenancy.setStatus(TenancyStatus.EXPIRED);
			closeInvites(tenancy);
			tenancies.save(tenancy);
			expired++;
		}
		return expired;
	}

	// -------------------------------------------------------------- helpers

	/** A party of the tenancy or an admin, else 404 (no existence leak, D-60). */
	Tenancy readable(UUID publicId, User me, AuthenticatedUser caller) {
		return visible(tenancies.findByPublicId(publicId), me, caller);
	}

	/** {@link #readable} with the tenancy row locked, for a state transition. */
	private Tenancy writable(UUID publicId, User me, AuthenticatedUser caller) {
		return visible(tenancies.lockByPublicId(publicId), me, caller);
	}

	private static Tenancy visible(Optional<Tenancy> tenancy, User me, AuthenticatedUser caller) {
		return tenancy.filter(t -> sideOf(t, me) != null || caller.hasRole(Role.ADMIN))
			.orElseThrow(() -> ApiException.notFound("Tenancy"));
	}

	/** The caller's side of the tenancy, or {@code null} when they are not a party. */
	static TenancyParty sideOf(Tenancy tenancy, User user) {
		if (tenancy.getLandlord().getId().equals(user.getId())) {
			return TenancyParty.LANDLORD;
		}
		if (tenancy.getTenant() != null && tenancy.getTenant().getId().equals(user.getId())) {
			return TenancyParty.TENANT;
		}
		return null;
	}

	/** Both sides confirmed it, or the landlord started it: not a tenant's one-sided record (D-142). */
	public static boolean mutual(Tenancy tenancy) {
		return tenancy.getConfirmedAt() != null || tenancy.getInitiatedBy() == TenancyParty.LANDLORD;
	}

	/** The owner of an add learns who matched only once that tenant confirms (LT-3). */
	public static boolean tenantHidden(Tenancy tenancy, TenancyParty side, boolean admin) {
		return side == TenancyParty.LANDLORD && !admin && tenancy.getInitiatedBy() == TenancyParty.LANDLORD
			&& tenancy.getConfirmedAt() == null;
	}

	static Role roleOf(TenancyParty side) {
		return side == TenancyParty.LANDLORD ? Role.LANDLORD : Role.TENANT;
	}

	public static User initiator(Tenancy tenancy) {
		return tenancy.getInitiatedBy() == TenancyParty.LANDLORD ? tenancy.getLandlord() : tenancy.getTenant();
	}

	User currentUser(AuthenticatedUser caller) {
		return users.findByPublicId(caller.publicId())
			.filter(user -> user.getDeletedAt() == null)
			.orElseThrow(TenancyService::unauthenticated);
	}

	LocalDate today() {
		return LocalDate.now(clock);
	}

	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MILLIS);
	}

	private void requirePending(Tenancy tenancy, String verb) {
		if (tenancy.getStatus() != TenancyStatus.PENDING_CONFIRMATION) {
			throw ApiException.conflict("invalid_transition",
				"A " + tenancy.getStatus() + " tenancy cannot be " + verb + ".");
		}
		if (tenancy.getCreatedAt().plus(CONFIRM_WINDOW).isBefore(now())) {
			throw ApiException.conflict("invalid_transition", "This request expired; ask for a new one.");
		}
	}

	private static void requireCounterparty(Tenancy tenancy, User me) {
		TenancyParty side = sideOf(tenancy, me);
		if (side == null || side == tenancy.getInitiatedBy()) {
			throw new ApiException(HttpStatus.FORBIDDEN, "not_counterparty",
				"Only the other party can confirm or decline this request.");
		}
	}

	private void requireDates(LocalDate start, LocalDate end) {
		List<ApiProblem.FieldError> errors = new ArrayList<>();
		LocalDate today = today();
		if (start.isAfter(today)) {
			errors.add(new ApiProblem.FieldError("startDate", "not_in_future",
				"Record a tenancy once it has started."));
		}
		if (end != null && end.isBefore(start)) {
			errors.add(new ApiProblem.FieldError("endDate", "before_start", "The end date is before the start date."));
		} else if (end != null && end.isAfter(today)) {
			errors.add(new ApiProblem.FieldError("endDate", "not_in_future",
				"Leave the end date empty for a current tenancy."));
		}
		if (!errors.isEmpty()) {
			throw ApiException.validation(errors);
		}
	}

	/** Whether the property is let as a whole home, one tenancy at a time (D-23); ROOM and PG take flatmates. */
	public static boolean wholeHome(Property property) {
		return property.getPropertyType() != PropertyType.ROOM && property.getPropertyType() != PropertyType.PG;
	}

	/**
	 * A whole home holds one tenancy at a time (D-23): a request or confirmation whose dates overlap a confirmed
	 * tenancy on the same property, of any tenant, is refused with {@code 409 tenancy_overlap} naming that tenancy's
	 * period. On a home with a real landlord only tenancies both sides confirmed or the landlord started hold dates:
	 * a tenant's one-sided record (D-142) never blocks the landlord's tenancies. Nothing is ended automatically; the home's landlord also gets the tenancy's id so they can end it
	 * first. The property row lock serialises concurrent confirmations on one home. ROOM and PG are exempt.
	 */
	private void requireHomeFree(Property property, Long excludeId, LocalDate start, LocalDate end, User me) {
		if (!wholeHome(property)) {
			return;
		}
		properties.lockById(property.getId());
		tenancies.findOverlappingOnProperty(property.getId(), excludeId == null ? -1L : excludeId, CONFIRMED, start,
				end == null ? OPEN_END : end).stream()
			.filter(t -> mutual(t) || UnclaimedLandlord.is(property.getLandlord()))
			.findFirst()
			.ifPresent(clash -> {
				Map<String, String> conflict = new LinkedHashMap<>();
				conflict.put("from", YearMonth.from(clash.getStartDate()).toString());
				if (clash.getEndDate() != null) {
					conflict.put("to", YearMonth.from(clash.getEndDate()).toString());
				}
				conflict.put("status", clash.getStatus().name());
				boolean ownersView = property.getLandlord().getId().equals(me.getId());
				if (ownersView) {
					conflict.put("tenancyId", clash.getPublicId().toString());
				}
				throw ApiException.tenancyOverlap(clash.getEndDate() == null
					? "This home already has a current tenancy since " + conflict.get("from")
						+ ". It must end before a new one can start."
					: "This home already has a tenancy from " + conflict.get("from") + " to " + conflict.get("to")
						+ " that overlaps these dates.", conflict);
			});
	}

	/**
	 * D-23: one tenant cannot hold two overlapping tenancies on the same property. A tenant's own request is checked
	 * against pending ones too; claim and confirm only against confirmed ones, so a sibling pending request never blocks.
	 */
	private void requireNoOverlap(Tenancy tenancy, Collection<TenancyStatus> against) {
		users.lockByPublicId(tenancy.getTenant().getPublicId());
		boolean overlap = !tenancies.lockOverlapping(tenancy.getProperty().getId(), tenancy.getTenant().getId(),
			tenancy.getId() == null ? -1L : tenancy.getId(), against, tenancy.getStartDate(),
			tenancy.getEndDate() == null ? OPEN_END : tenancy.getEndDate()).isEmpty();
		if (overlap) {
			throw ApiException.conflict("tenancy_overlap",
				"This tenant already has a tenancy on this home for overlapping dates.");
		}
	}

	private static void requireRole(User user, Role role) {
		if (!user.hasRole(role)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "role_required",
				"Add the " + role.name().toLowerCase(Locale.ROOT) + " role to your account first.");
		}
	}

	private static void requireEmailVerified(User user) {
		if (user.getEmailVerifiedAt() == null) {
			throw ApiException.rule("email_not_verified", "Your email address is not verified.");
		}
	}

	private void closeInvites(Tenancy tenancy) {
		if (tenancy.getId() == null) {
			return;
		}
		List<InviteToken> open = invites.findByTenancyIdAndUsedAtIsNull(tenancy.getId());
		open.forEach(invite -> invite.setUsedAt(now()));
		invites.saveAll(open);
	}

	private static String normaliseEmail(String email) {
		return email == null || email.isBlank() ? null : email.trim().toLowerCase(Locale.ROOT);
	}

	private static ApiException unauthenticated() {
		return new ApiException(HttpStatus.UNAUTHORIZED, "unauthenticated", "Sign in to continue.");
	}

	TenancyView view(Tenancy t, User me, AuthenticatedUser caller) {
		TenancyParty side = sideOf(t, me);
		boolean admin = caller.hasRole(Role.ADMIN);
		boolean pending = t.getStatus() == TenancyStatus.PENDING_CONFIRMATION;
		boolean counterparty = side != null && side != t.getInitiatedBy();
		boolean creator = side != null && side == t.getInitiatedBy() && EDITABLE.contains(t.getStatus());
		boolean confirmed = CONFIRMED.contains(t.getStatus());
		// A one-sided stay that already stands: the other party may back it (LT-1, LT-8).
		boolean backable = confirmed && counterparty && t.getConfirmedAt() == null;
		TenancyActions actions = side == null && !admin ? TenancyActions.NONE : new TenancyActions(
			pending && counterparty || backable,
			pending && counterparty,
			pending && side == t.getInitiatedBy(),
			t.getStatus() == TenancyStatus.ACTIVE,
			// Rent changes need a move-in month to count from (LT-12).
			side != null && confirmed && t.getStartDate() != null,
			creator,
			creator && t.getConfirmedAt() == null,
			canSayNotMe(t, me));
		boolean tenantHidden = tenantHidden(t, side, admin);
		boolean ownerAdd = t.getInitiatedBy() == TenancyParty.LANDLORD;
		TenancyView.LinkState linkState = !ownerAdd ? TenancyView.LinkState.NONE
			: t.getConfirmedAt() != null ? TenancyView.LinkState.CONFIRMED : TenancyView.LinkState.WAITING;
		boolean seesContact = admin || side == TenancyParty.LANDLORD;
		Property p = t.getProperty();
		// The latest confirmed rent in effect today, and the date it applies from.
		Optional<RentRecord> inEffect = confirmed
			? rentRecords.findByTenancyIdOrderByEffectiveFromAsc(t.getId()).stream()
			.filter(r -> r.getStatus() == RentRecordStatus.CONFIRMED && !r.getEffectiveFrom().isAfter(today()))
			.reduce((a, b) -> b)
			: Optional.empty();
		Long currentRent = confirmed ? inEffect.map(RentRecord::getMonthlyRentInr).orElse(t.getInitialRentInr()) : null;
		// Rent records start on the first of a month; the rent never applies before the tenancy starts.
		// An undated stay's rent has no "from" month (LT-12).
		LocalDate currentRentFrom = currentRent != null && t.getStartDate() != null
			? inEffect.map(RentRecord::getEffectiveFrom).filter(from -> from.isAfter(t.getStartDate()))
			.orElse(t.getStartDate())
			: null;
		return new TenancyView(
			t.getPublicId(),
			new TenancyPropertyRef(p.getPublicId(), p.getBuildingName(), p.getLocality(), CityRef.of(p.getCity()),
				p.getUnitLabel(), p.getPropertyType()),
			side,
			party(t.getLandlord()),
			t.getTenant() == null || tenantHidden ? null : party(t.getTenant()),
			admin ? t.getInviteEmail() : side == TenancyParty.LANDLORD ? maskEmail(t.getInviteEmail()) : null,
			seesContact ? TenantMatcher.Contact.maskPhone(t.getInvitePhoneLast4()) : null,
			// The linked tenant sees the name they were added under, so they recognise the stay (§5).
			seesContact || side == TenancyParty.TENANT ? t.getTenantName() : null,
			linkState,
			t.getStartDate(),
			t.getEndDate(),
			t.getInitialRentInr(),
			currentRent,
			currentRentFrom,
			t.getDepositInr(),
			t.getDepositRefundedInr(),
			t.getStatus(),
			t.getInitiatedBy(),
			t.getDeclineReason(),
			t.getEvidenceLevel(),
			t.getCreatedAt(),
			pending ? t.getCreatedAt().plus(CONFIRM_WINDOW) : null,
			t.getConfirmedAt(),
			t.getEndedAt(),
			actions,
			side == TenancyParty.TENANT && reviews.existsByTenancyIdAndAuthorId(t.getId(), me.getId()),
			side == TenancyParty.TENANT ? reviews.findByTenancyIdAndDirection(t.getId(),
				ReviewDirection.TENANT_TO_PROPERTY).map(Review::getStatus).orElse(null) : null,
			VerificationState.of(t.getVerificationStatus()),
			null);
	}

	/** {@code priya@gmail.com} → {@code p***@g***.com}: enough for the landlord to recognise, not to read. */
	static String maskEmail(String email) {
		if (email == null) {
			return null;
		}
		int at = email.indexOf('@');
		String local = at > 0 ? email.substring(0, at) : email;
		String domain = at >= 0 ? email.substring(at + 1) : "";
		int dot = domain.lastIndexOf('.');
		String suffix = dot >= 0 ? domain.substring(dot) : "";
		return local.charAt(0) + "***@" + (domain.isEmpty() ? "" : domain.charAt(0)) + "***" + suffix;
	}

	static PartyRef party(User user) {
		if (UnclaimedLandlord.is(user)) {
			return new PartyRef(null, UnclaimedLandlord.PUBLIC_NAME);
		}
		if (user.getStatus() == UserStatus.DELETED) {
			return new PartyRef(null, PublicNames.DELETED_USER);
		}
		return new PartyRef(user.getPublicId(), PublicNames.of(user));
	}

}
