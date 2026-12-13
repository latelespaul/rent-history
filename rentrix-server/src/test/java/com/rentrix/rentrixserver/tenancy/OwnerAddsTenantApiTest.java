package com.rentrix.rentrixserver.tenancy;

import com.jayway.jsonpath.JsonPath;
import com.rentrix.rentrixserver.account.AccountDeletionService;
import com.rentrix.rentrixserver.identity.CheckedBy;
import com.rentrix.rentrixserver.identity.IdHasher;
import com.rentrix.rentrixserver.identity.IdentityMethod;
import com.rentrix.rentrixserver.identity.IdentityStatus;
import com.rentrix.rentrixserver.identity.IdentityVerification;
import com.rentrix.rentrixserver.identity.IdentityVerificationRepository;
import com.rentrix.rentrixserver.property.Property;
import com.rentrix.rentrixserver.property.PropertyStatus;
import com.rentrix.rentrixserver.property.PropertyTestSupport;
import com.rentrix.rentrixserver.review.Review;
import com.rentrix.rentrixserver.review.ReviewDirection;
import com.rentrix.rentrixserver.review.ReviewRepository;
import com.rentrix.rentrixserver.review.ReviewService;
import com.rentrix.rentrixserver.review.ReviewStatus;
import com.rentrix.rentrixserver.security.AuthenticatedUser;
import com.rentrix.rentrixserver.support.IntegrationTest;
import com.rentrix.rentrixserver.support.RecordingEmailSender;
import com.rentrix.rentrixserver.support.TestData;
import com.rentrix.rentrixserver.user.Role;
import com.rentrix.rentrixserver.user.User;
import com.rentrix.rentrixserver.user.UserRepository;
import com.rentrix.rentrixserver.user.UserStatus;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Landlord-adds-tenant slice S3 (rentrix-docs/design/landlord-adds-tenant.md §4, §5, §8, §11): the owner adds a
 * tenant with every field optional, the silent link on a verified email or phone (LT-3), "Is this you?" and "Not me"
 * (LT-4), the contact freeze (LT-9), the LT-7 reveal, the {@code 409 tenancy_exists} dedupe (LT-8) and undated stays
 * (LT-12).
 */
@IntegrationTest
@Transactional
@ExtendWith(OutputCaptureExtension.class)
class OwnerAddsTenantApiTest {

	private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);
	private static final Pattern INVITE_TOKEN = Pattern.compile("token=([A-Za-z0-9_-]+)");
	private static final String TENANT_REVIEW = """
		{"tenant": {"ratingOverall": 4, "criteria": {"RENT_ON_TIME": 5, "CARE_OF_HOME": 4}, "wouldRecommend": true,
		            "body": "Paid on time every month and left the flat clean when the lease ended."}}
		""";

	@Autowired
	MockMvc mvc;

	@Autowired
	TestData data;

	@Autowired
	PropertyTestSupport support;

	@Autowired
	TenancyRepository tenancies;

	@Autowired
	RentRecordRepository rentRecords;

	@Autowired
	ReviewRepository reviews;

	@Autowired
	ReviewService reviewService;

	@Autowired
	IdentityVerificationRepository checks;

	@Autowired
	IdHasher hasher;

	@Autowired
	UserRepository users;

	@Autowired
	RecordingEmailSender mail;

	@Autowired
	AccountDeletionService deletion;

	@Autowired
	EntityManager em;

	// ------------------------------------------------------------ helpers

	private Property home(User owner) {
		return data.property(owner, "BLR", "Koramangala", PropertyStatus.PUBLISHED);
	}

	private static String phone() {
		return "98" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
	}

	/** A {@code VERIFIED} phone check of {@code number} (10 digits) on {@code user}, as the SMS code leaves it. */
	private void verifiedPhone(User user, String number, IdentityMethod method) {
		IdentityVerification check = new IdentityVerification();
		check.setUser(user);
		check.setMethod(method);
		check.setStatus(IdentityStatus.VERIFIED);
		check.setLast4(number.substring(6));
		check.setValueHmac(hasher.hmac("+91" + number));
		check.setCheckedBy(CheckedBy.OTP);
		check.setVerifiedAt(Instant.parse("2025-01-02T00:00:00Z"));
		checks.save(check);
	}

	private ResultActions add(User owner, String json) throws Exception {
		return mvc.perform(post("/tenancies").header("Authorization", support.bearer(owner))
			.contentType(MediaType.APPLICATION_JSON).content(json));
	}

	private String added(User owner, String json) throws Exception {
		String body = add(owner, json).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.id");
	}

	private static String body(Property home, String fields) {
		return "{\"propertyId\": \"" + home.getPublicId() + "\"" + (fields.isBlank() ? "" : ", " + fields) + "}";
	}

	private ResultActions act(User caller, String id, String action) throws Exception {
		return mvc.perform(post("/tenancies/" + id + "/" + action).header("Authorization", support.bearer(caller)));
	}

	private ResultActions get(User caller, String id) throws Exception {
		return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/tenancies/" + id)
			.header("Authorization", support.bearer(caller)));
	}

	private ResultActions edit(User caller, String id, String json) throws Exception {
		return mvc.perform(patch("/tenancies/" + id).header("Authorization", support.bearer(caller))
			.contentType(MediaType.APPLICATION_JSON).content(json));
	}

	private ResultActions reviewTenant(User owner, String id) throws Exception {
		return mvc.perform(post("/tenancies/" + id + "/review-form").header("Authorization", support.bearer(owner))
			.contentType(MediaType.APPLICATION_JSON).content(TENANT_REVIEW));
	}

	private Tenancy stored(String id) {
		em.flush();
		em.clear();
		return tenancies.findByPublicId(UUID.fromString(id)).orElseThrow();
	}

	private ResultActions mine(User caller) throws Exception {
		return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
			.get("/me/tenancies?role=TENANT").header("Authorization", support.bearer(caller)));
	}

	// ------------------------------------------------------- every field optional

	@Test
	void anOwnerAddsATenantWithNothingButTheHomeAndItStandsAtOnce() throws Exception {
		User owner = data.approved("Bare Owner", Role.LANDLORD);
		String id = added(owner, body(home(owner), ""));
		get(owner, id).andExpect(status().isOk())
			.andExpect(jsonPath("$.status").value("ACTIVE"))
			.andExpect(jsonPath("$.initiatedBy").value("LANDLORD"))
			.andExpect(jsonPath("$.linkState").value("WAITING"))
			.andExpect(jsonPath("$.startDate").doesNotExist())
			.andExpect(jsonPath("$.tenant").doesNotExist())
			.andExpect(jsonPath("$.expiresAt").doesNotExist())
			.andExpect(jsonPath("$.verificationStatus").value("UNVERIFIED"))
			.andExpect(jsonPath("$.actions.addRentRecord").value(false));
		assertThat(stored(id).getTenant()).isNull();
	}

	@Test
	void theTypedContactIsPrivateMaskedToTheOwnerAndNeverInTheLogs(CapturedOutput output) throws Exception {
		User owner = data.approved("Private Owner", Role.LANDLORD);
		String number = phone();
		String email = "priya-" + UUID.randomUUID() + "@example.test";
		String id = added(owner, body(home(owner), """
			"counterpartyName": "Priya S.", "counterpartyEmail": "%s", "counterpartyPhone": "+91 %s"
			""".formatted(email, number)));
		get(owner, id)
			.andExpect(jsonPath("$.tenantLabel").value("Priya S."))
			.andExpect(jsonPath("$.inviteEmail").value("p***@e***.test"))
			.andExpect(jsonPath("$.invitePhone").value("+91 XXXXXX" + number.substring(6)));
		Tenancy row = stored(id);
		assertThat(row.getInvitePhoneHmac()).isEqualTo(hasher.hmac("+91" + number)).doesNotContain(number);
		assertThat(row.getInvitePhoneLast4()).isEqualTo(number.substring(6));
		assertThat(output.getOut() + output.getErr()).doesNotContain(number).doesNotContain(email);
	}

	@Test
	void aPhoneThatIsNotAnIndianMobileIsRefusedOnItsField() throws Exception {
		User owner = data.approved("Typo Owner", Role.LANDLORD);
		add(owner, body(home(owner), "\"counterpartyPhone\": \"12345\""))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.errors[0].field").value("counterpartyPhone"));
	}

	@Test
	void anOwnerCannotNameThemselves() throws Exception {
		User owner = data.approved("Self Owner", Role.LANDLORD);
		String number = phone();
		verifiedPhone(owner, number, IdentityMethod.TRUECALLER);
		Property home = home(owner);
		add(owner, body(home, "\"counterpartyEmail\": \"" + owner.getEmail().toUpperCase() + "\""))
			.andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("invite_self"));
		add(owner, body(home, "\"counterpartyPhone\": \"" + number + "\""))
			.andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("invite_self"));
	}

	// --------------------------------------------------------------- silent link

	@Test
	void aPhoneVerifiedOnExactlyOneAccountLinksItSilently() throws Exception {
		User owner = data.approved("Phone Owner", Role.LANDLORD);
		User tenant = data.verified("Phone Tenant", Role.TENANT);
		String number = phone();
		verifiedPhone(tenant, number, IdentityMethod.PHONE_OTP);
		String id = added(owner, body(home(owner), "\"counterpartyName\": \"Ravi\", \"counterpartyPhone\": \""
			+ number + "\""));
		assertThat(stored(id).getTenant().getId()).isEqualTo(tenant.getId());
		// The owner cannot tell: no tenant, the same state as no match (LT-3).
		get(owner, id).andExpect(jsonPath("$.tenant").doesNotExist()).andExpect(jsonPath("$.linkState").value("WAITING"));
		// The tenant sees "Is this you?" with the name they were added under, and no contact.
		mine(tenant).andExpect(jsonPath("$.items", hasSize(1)))
			.andExpect(jsonPath("$.items[0].id").value(id))
			.andExpect(jsonPath("$.items[0].tenantLabel").value("Ravi"))
			.andExpect(jsonPath("$.items[0].invitePhone").doesNotExist())
			.andExpect(jsonPath("$.items[0].actions.confirm").value(true))
			.andExpect(jsonPath("$.items[0].actions.notMe").value(true));
		assertThat(mail.last(tenant.getEmail()).subject()).startsWith("Is this you?");
	}

	@Test
	void aPhoneOnTwoAccountsOrOnNoneLinksNobody() throws Exception {
		User owner = data.approved("Shared Phone Owner", Role.LANDLORD);
		User first = data.verified("First Holder", Role.TENANT);
		User second = data.verified("Second Holder", Role.TENANT);
		String shared = phone();
		verifiedPhone(first, shared, IdentityMethod.PHONE_OTP);
		verifiedPhone(second, shared, IdentityMethod.TRUECALLER);
		Property home = home(owner);
		String two = added(owner, body(home, "\"counterpartyPhone\": \"" + shared + "\""));
		String none = added(owner, body(home, "\"counterpartyPhone\": \"" + phone() + "\""));
		assertThat(stored(two).getTenant()).isNull();
		assertThat(stored(none).getTenant()).isNull();
		mine(first).andExpect(jsonPath("$.items", hasSize(0)));
	}

	@Test
	void anEmailAndAPhoneOfTwoDifferentAccountsLinkNobody() throws Exception {
		User owner = data.approved("Clash Owner", Role.LANDLORD);
		User byEmail = data.verified("Email Holder", Role.TENANT);
		User byPhone = data.verified("Phone Holder", Role.TENANT);
		String number = phone();
		verifiedPhone(byPhone, number, IdentityMethod.PHONE_OTP);
		String id = added(owner, body(home(owner), "\"counterpartyEmail\": \"" + byEmail.getEmail()
			+ "\", \"counterpartyPhone\": \"" + number + "\""));
		assertThat(stored(id).getTenant()).isNull();
		// Both on the same account do link.
		verifiedPhone(byEmail, phone(), IdentityMethod.PHONE_OTP);
		String same = added(owner, body(home(owner), "\"counterpartyEmail\": \"" + byPhone.getEmail()
			+ "\", \"counterpartyPhone\": \"" + number + "\""));
		assertThat(stored(same).getTenant().getId()).isEqualTo(byPhone.getId());
	}

	@Test
	void aDeletedSuspendedOrUnverifiedAccountIsNeverLinked() throws Exception {
		User owner = data.approved("Careful Owner", Role.LANDLORD);
		User suspended = data.verified("Suspended Tenant", Role.TENANT);
		suspended.setStatus(UserStatus.SUSPENDED);
		users.save(suspended);
		User gone = data.verified("Gone Tenant", Role.TENANT);
		String number = phone();
		verifiedPhone(gone, number, IdentityMethod.PHONE_OTP);
		gone.setStatus(UserStatus.DELETED);
		gone.setDeletedAt(Instant.now());
		users.save(gone);
		User unverified = data.user("Unverified Email", Role.TENANT);
		Property home = home(owner);
		for (String contact : new String[] {"\"counterpartyEmail\": \"" + suspended.getEmail() + "\"",
			"\"counterpartyPhone\": \"" + number + "\"",
			"\"counterpartyEmail\": \"" + unverified.getEmail() + "\""}) {
			assertThat(stored(added(owner, body(home, contact))).getTenant()).isNull();
		}
	}

	// ------------------------------------------------------- Is this you? / Not me

	@Test
	void yesIRentedItConfirmsAddsTheRoleClearsTheContactAndNamesTheTenant() throws Exception {
		User owner = data.approved("Yes Owner", Role.LANDLORD);
		User tenant = data.verified("Yes Tenant", Role.LANDLORD);
		String id = added(owner, body(home(owner), "\"counterpartyName\": \"Ana\", \"counterpartyEmail\": \""
			+ tenant.getEmail() + "\", \"initialRentInr\": 21000, \"startDate\": \"" + TODAY.minusMonths(5) + "\""));
		act(tenant, id, "confirm").andExpect(status().isOk())
			.andExpect(jsonPath("$.status").value("ACTIVE"))
			.andExpect(jsonPath("$.linkState").value("CONFIRMED"))
			.andExpect(jsonPath("$.accessToken").exists())
			.andExpect(jsonPath("$.actions.notMe").value(false));
		assertThat(users.findById(tenant.getId()).orElseThrow().hasRole(Role.TENANT)).isTrue();
		get(owner, id).andExpect(jsonPath("$.tenant.id").value(tenant.getPublicId().toString()))
			.andExpect(jsonPath("$.inviteEmail").doesNotExist())
			.andExpect(jsonPath("$.tenantLabel").doesNotExist());
		// The owner's proposed starting rent is now confirmed by both (D-25).
		Tenancy row = stored(id);
		assertThat(rentRecords.findByTenancyIdOrderByEffectiveFromAsc(row.getId()))
			.singleElement().satisfies(r -> assertThat(r.getStatus()).isEqualTo(RentRecordStatus.CONFIRMED));
		act(tenant, id, "not-me").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("invalid_transition"));
	}

	@Test
	void notMeUnlinksFreezesTheContactAndNoLaterMatchOrClaimRelinks() throws Exception {
		User owner = data.approved("Not Me Owner", Role.LANDLORD);
		User wrong = data.verified("Wrong Person", Role.TENANT);
		User other = data.verified("Other Person", Role.TENANT);
		String id = added(owner, body(home(owner), "\"counterpartyEmail\": \"" + wrong.getEmail()
			+ "\", \"livesThere\": false"));
		reviewTenant(owner, id).andExpect(status().isCreated())
			.andExpect(jsonPath("$.tenant.status").value("AWAITING_REVEAL"));
		assertThat(reviews.findByTenancyId(stored(id).getId()).getFirst().getSubjectUser().getId())
			.isEqualTo(wrong.getId());

		act(wrong, id, "not-me").andExpect(status().isOk());
		Tenancy row = stored(id);
		assertThat(row.getTenant()).isNull();
		assertThat(row.getLinkRefusedBy().getId()).isEqualTo(wrong.getId());
		Review review = reviews.findByTenancyId(row.getId()).getFirst();
		assertThat(review.getSubjectUser()).isNull();
		assertThat(review.getStatus()).isEqualTo(ReviewStatus.AWAITING_REVEAL);
		get(wrong, id).andExpect(status().isNotFound());
		// "Not linked yet" for the owner, as for no match (§5).
		get(owner, id).andExpect(jsonPath("$.linkState").value("WAITING")).andExpect(jsonPath("$.tenant").doesNotExist());

		// The contact is frozen: A -> B is refused, so A -> B -> A can never re-link A (LT-9).
		edit(owner, id, "{\"tenant\": {\"email\": \"" + other.getEmail() + "\"}}")
			.andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("contact_frozen"));
		edit(owner, id, "{\"tenant\": {\"name\": \"Someone\", \"email\": \"" + wrong.getEmail() + "\"}}")
			.andExpect(status().isOk());
		assertThat(stored(id).getTenant()).isNull();
	}

	@Test
	void notMeBlocksAnInviteClaimOnThatStay() throws Exception {
		User owner = data.approved("Claim Owner", Role.LANDLORD);
		String email = "later-" + UUID.randomUUID() + "@example.test";
		String id = added(owner, body(home(owner), "\"counterpartyEmail\": \"" + email + "\""));
		Matcher token = INVITE_TOKEN.matcher(mail.last(email).body());
		assertThat(token.find()).isTrue();

		User invitee = data.verified("Late Invitee", Role.TENANT);
		invitee.setEmail(email);
		users.save(invitee);
		claim(invitee, token.group(1)).andExpect(status().isOk())
			.andExpect(jsonPath("$.status").value("ACTIVE"))
			.andExpect(jsonPath("$.actions.notMe").value(true));
		act(invitee, id, "not-me").andExpect(status().isOk());

		Tenancy row = stored(id);
		row.setTenant(null);
		InviteToken reopened = new InviteToken();
		String raw = InviteTokens.newToken();
		reopened.setTenancy(row);
		reopened.setTokenHash(InviteTokens.hash(raw));
		reopened.setEmail(email);
		reopened.setExpiresAt(Instant.now().plus(Duration.ofDays(1)));
		em.persist(reopened);
		claim(invitee, raw).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("invalid_transition"));
	}

	@Test
	void anInviteSentBeforeS3StillClaimsTheMigratedActiveRow() throws Exception {
		User owner = data.approved("Old Invite Owner", Role.LANDLORD);
		Property home = home(owner);
		Tenancy migrated = data.tenancy(home, null, TODAY.minusMonths(4), null, TenancyStatus.ACTIVE);
		migrated.setInviteEmail("old-" + UUID.randomUUID() + "@example.test");
		tenancies.save(migrated);
		String raw = InviteTokens.newToken();
		InviteToken invite = new InviteToken();
		invite.setTenancy(migrated);
		invite.setTokenHash(InviteTokens.hash(raw));
		invite.setEmail(migrated.getInviteEmail());
		invite.setExpiresAt(Instant.now().plus(Duration.ofDays(3)));
		em.persist(invite);
		User invitee = data.verified("Old Invitee", Role.TENANT);
		invitee.setEmail(migrated.getInviteEmail());
		users.save(invitee);
		claim(invitee, raw).andExpect(status().isOk()).andExpect(jsonPath("$.myRole").value("TENANT"));
		act(invitee, migrated.getPublicId().toString(), "confirm").andExpect(status().isOk())
			.andExpect(jsonPath("$.linkState").value("CONFIRMED"));
		// Its starting rent, which no S3 add proposed, enters the rent history confirmed by both (D-25).
		assertThat(rentRecords.findByTenancyIdOrderByEffectiveFromAsc(migrated.getId())).singleElement()
			.satisfies(r -> {
				assertThat(r.getStatus()).isEqualTo(RentRecordStatus.CONFIRMED);
				assertThat(r.getMonthlyRentInr()).isEqualTo(25_000L);
				assertThat(r.getEffectiveFrom()).isEqualTo(TODAY.minusMonths(4).withDayOfMonth(1));
			});
	}

	@Test
	void theOwnersReviewTaskAndReviewNameNobodyUntilTheLinkedTenantConfirms() throws Exception {
		User owner = data.approved("Quiet Owner", Role.LANDLORD);
		User tenant = data.verified("Quiet Tenant", Role.TENANT);
		String id = added(owner, body(home(owner), "\"counterpartyEmail\": \"" + tenant.getEmail()
			+ "\", \"livesThere\": false"));
		assertThat(stored(id).getTenant().getId()).isEqualTo(tenant.getId());
		// LT-3: the same as no match.
		mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/me/review-tasks")
				.header("Authorization", support.bearer(owner)))
			.andExpect(jsonPath("$", hasSize(1)))
			.andExpect(jsonPath("$[0].counterparty.id").doesNotExist())
			.andExpect(jsonPath("$[0].counterparty.shortName").value("Your tenant"));
		String body = reviewTenant(owner, id).andExpect(status().isCreated())
			.andExpect(jsonPath("$.tenant.subject").doesNotExist())
			.andReturn().getResponse().getContentAsString();
		String reviewId = JsonPath.read(body, "$.tenant.id");
		getReview(owner, reviewId).andExpect(jsonPath("$.subject").doesNotExist());

		act(tenant, id, "confirm").andExpect(status().isOk());
		getReview(owner, reviewId).andExpect(jsonPath("$.subject.id").value(tenant.getPublicId().toString()));
	}

	@Test
	void editingAnEndedOwnersAddWithNoDatesKeepsItEnded() throws Exception {
		User owner = data.approved("Keep Ended Owner", Role.LANDLORD);
		Property home = home(owner);
		// Ended through "end" while undated: it keeps its end date, which the edit form does not send back.
		String undated = added(owner, body(home, "\"initialRentInr\": 15000"));
		mvc.perform(post("/tenancies/" + undated + "/end").header("Authorization", support.bearer(owner))
				.contentType(MediaType.APPLICATION_JSON).content("{\"endDate\": \"" + TODAY.minusDays(3) + "\"}"))
			.andExpect(status().isOk());
		edit(owner, undated, "{\"initialRentInr\": 16000}")
			.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ENDED"))
			.andExpect(jsonPath("$.endDate").value(TODAY.minusDays(3).toString()));
		assertThat(stored(undated).getEndedAt()).isNotNull();
		// A dated stay that ended whose owner clears both dates.
		String dated = added(owner, body(home, "\"startDate\": \"" + TODAY.minusYears(3) + "\", \"endDate\": \""
			+ TODAY.minusYears(2) + "\", \"initialRentInr\": 20000"));
		edit(owner, dated, "{\"initialRentInr\": 20000}")
			.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ENDED"))
			.andExpect(jsonPath("$.startDate").doesNotExist())
			.andExpect(jsonPath("$.endDate").doesNotExist());
		assertThat(stored(dated).getEndedAt()).isNotNull();
	}

	@Test
	void notMeOnAStayTheTenantStartedIsRefusedAndItsOwnerReviewStaysPublished() throws Exception {
		User owner = data.approved("Tenant Start Owner", Role.LANDLORD);
		User tenant = data.approved("Tenant Starter", Role.TENANT);
		Tenancy own = data.tenancy(home(owner), tenant, TODAY.minusYears(1), TODAY.minusMonths(1), TenancyStatus.ENDED);
		own.setInitiatedBy(TenancyParty.TENANT);
		own.setConfirmedAt(null);
		tenancies.save(own);
		String id = own.getPublicId().toString();
		reviewTenant(owner, id).andExpect(status().isCreated());
		// The tenant's review of the owner reveals both (D-46): the stay is tenant-backed, they started it (LT-7).
		mvc.perform(post("/tenancies/" + id + "/review-form").header("Authorization", support.bearer(tenant))
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"landlord": {"ratingOverall": 4, "body": "Fixed things quickly and returned the deposit on time."}}
					"""))
			.andExpect(status().isCreated());
		assertThat(reviews.findByTenancyIdAndDirection(own.getId(), ReviewDirection.LANDLORD_TO_TENANT).orElseThrow()
			.getStatus()).isEqualTo(ReviewStatus.PUBLISHED);

		act(tenant, id, "not-me").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("invalid_transition"));
		assertThat(reviews.findByTenancyIdAndDirection(own.getId(), ReviewDirection.LANDLORD_TO_TENANT).orElseThrow()
			.getStatus()).isEqualTo(ReviewStatus.PUBLISHED);
	}

	// --------------------------------------------------------------- LT-7 reveal

	@Test
	void anOwnersReviewOfATenantPublishesOnlyOnceTheTenantBacksTheStay() throws Exception {
		User owner = data.approved("Backing Owner", Role.LANDLORD);
		String email = "backing-" + UUID.randomUUID() + "@example.test";
		String id = added(owner, body(home(owner), "\"counterpartyEmail\": \"" + email + "\", \"livesThere\": false"));
		reviewTenant(owner, id).andExpect(status().isCreated());
		Tenancy row = stored(id);
		Review review = reviews.findByTenancyId(row.getId()).getFirst();
		assertThat(review.getSubjectUser()).isNull();
		review.setSubmittedAt(Instant.now().minus(Duration.ofDays(30)));
		reviews.saveAndFlush(review);
		assertThat(reviewService.revealDue()).isZero();

		User tenant = data.verified("Backing Tenant", Role.TENANT);
		tenant.setEmail(email);
		users.save(tenant);
		Matcher token = INVITE_TOKEN.matcher(mail.last(email).body());
		assertThat(token.find()).isTrue();
		claim(tenant, token.group(1)).andExpect(status().isOk());
		// Linked, not yet confirmed: still nothing, and the tenant cannot review the owner before "Yes" (LT-4).
		assertThat(reviewService.revealDue()).isZero();
		mvc.perform(post("/tenancies/" + id + "/review-form").header("Authorization", support.bearer(tenant))
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"landlord": {"ratingOverall": 4, "body": "Fixed things quickly and returned the deposit on time."}}
					"""))
			.andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("confirm_first"));

		act(tenant, id, "confirm").andExpect(status().isOk());
		// Backed just now: 14 days from the backing time, not from the submission.
		assertThat(reviewService.revealDue()).isZero();
		Tenancy backed = stored(id);
		backed.setConfirmedAt(Instant.now().minus(Duration.ofDays(15)));
		tenancies.saveAndFlush(backed);
		assertThat(reviewService.revealDue()).isEqualTo(1);
		Review published = reviews.findByTenancyId(backed.getId()).getFirst();
		assertThat(published.getStatus()).isEqualTo(ReviewStatus.PUBLISHED);
		assertThat(published.getSubjectUser().getId()).isEqualTo(tenant.getId());
		// D-175: the tenant still sees nothing of it.
		mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
				.get("/me/reviews/received?as=TENANT").header("Authorization", support.bearer(tenant)))
			.andExpect(jsonPath("$.items", hasSize(0)));
	}

	// ------------------------------------------------------------ LT-8 dedupe

	@Test
	void aContactThatNamesATenantsOwnRecordOnTheHomeAnswersTenancyExists() throws Exception {
		User owner = data.approved("Dedupe Owner", Role.LANDLORD);
		User tenant = data.approved("Recording Tenant", Role.TENANT);
		Property home = home(owner);
		Tenancy own = data.tenancy(home, tenant, TODAY.minusMonths(9), null, TenancyStatus.ACTIVE);
		own.setInitiatedBy(TenancyParty.TENANT);
		own.setConfirmedAt(null);
		tenancies.save(own);
		// Undated, so no overlap: the contact match alone answers.
		add(owner, body(home, "\"counterpartyEmail\": \"" + tenant.getEmail() + "\""))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("tenancy_exists"))
			.andExpect(jsonPath("$.conflict.tenancyId").value(own.getPublicId().toString()));
		// The owner confirms the tenant's record instead: "Owner confirmed".
		act(owner, own.getPublicId().toString(), "confirm").andExpect(status().isOk())
			.andExpect(jsonPath("$.confirmedAt").exists())
			.andExpect(jsonPath("$.status").value("ACTIVE"))
			.andExpect(jsonPath("$.linkState").value("NONE"));
	}

	// ------------------------------------------------------------ LT-12 undated

	@Test
	void anUndatedStayIsOutOfRentHistoryAndOverlapAndNeedsAMoveInMonthBeforeItsReview() throws Exception {
		User owner = data.approved("Undated Owner", Role.LANDLORD);
		Property home = home(owner);
		String id = added(owner, body(home, "\"initialRentInr\": 30000"));
		// It holds no dates: a dated stay on the same whole home is not refused.
		String dated = added(owner, body(home, "\"startDate\": \"" + TODAY.minusYears(3) + "\", \"endDate\": \""
			+ TODAY.minusYears(2) + "\", \"initialRentInr\": 20000"));
		mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
				.get("/properties/" + home.getPublicId() + "/rent-history").header("Authorization", support.bearer(owner)))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$..monthlyRentInr", hasSize(1)));
		assertThat(rentRecords.findByTenancyIdOrderByEffectiveFromAsc(stored(id).getId())).isEmpty();
		assertThat(dated).isNotEqualTo(id);

		reviewTenant(owner, id).andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.code").value("start_date_required"));
		mvc.perform(post("/tenancies/" + id + "/rent-records").header("Authorization", support.bearer(owner))
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"effectiveFrom\": \"" + TODAY.withDayOfMonth(1) + "\", \"monthlyRentInr\": 31000}"))
			.andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("start_date_required"));

		// The review task lists it for the owner with no period, last.
		mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/me/review-tasks")
				.header("Authorization", support.bearer(owner)))
			.andExpect(jsonPath("$[-1].tenancyId").value(id))
			.andExpect(jsonPath("$[-1].period").doesNotExist());

		// A move-in month writes the first rent record from it; then the review is accepted.
		edit(owner, id, "{\"startDate\": \"" + TODAY.minusMonths(4).withDayOfMonth(1) + "\", \"initialRentInr\": 30000}")
			.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
		assertThat(rentRecords.findByTenancyIdOrderByEffectiveFromAsc(stored(id).getId()))
			.singleElement().satisfies(r -> assertThat(r.getEffectiveFrom()).isEqualTo(TODAY.minusMonths(4).withDayOfMonth(1)));
		reviewTenant(owner, id).andExpect(status().isCreated());
	}

	@Test
	void anUndatedStayThatEndedIsReviewableAtOnceAndStaysEndedThroughEditAndConfirm() throws Exception {
		User owner = data.approved("Ended Owner", Role.LANDLORD);
		User tenant = data.verified("Ended Tenant", Role.TENANT);
		String id = added(owner, body(home(owner), "\"counterpartyEmail\": \"" + tenant.getEmail()
			+ "\", \"livesThere\": false, \"initialRentInr\": 18000"));
		get(owner, id).andExpect(jsonPath("$.status").value("ENDED")).andExpect(jsonPath("$.endDate").doesNotExist());
		assertThat(stored(id).getEndedAt()).isNotNull();
		edit(owner, id, "{\"initialRentInr\": 19000, \"tenant\": {\"name\": \"Mehul\", \"email\": \""
			+ tenant.getEmail() + "\"}}").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ENDED"));
		act(tenant, id, "confirm").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ENDED"));
		// No rent record for an undated stay, and no error (LT-12).
		assertThat(rentRecords.findByTenancyIdOrderByEffectiveFromAsc(stored(id).getId())).isEmpty();
		reviewTenant(owner, id).andExpect(status().isCreated());
		// A start date on it needs an end date too.
		edit(owner, id, "{\"startDate\": \"" + TODAY.minusYears(1) + "\", \"initialRentInr\": 19000}")
			.andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.errors[0].field").value("endDate"));
	}

	@Test
	void aDatedStayTheTenantLeftNeedsItsEndDate() throws Exception {
		User owner = data.approved("Dated Owner", Role.LANDLORD);
		add(owner, body(home(owner), "\"startDate\": \"" + TODAY.minusYears(1) + "\", \"livesThere\": false"))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.errors[0].field").value("endDate"));
		add(owner, body(home(owner), "\"endDate\": \"" + TODAY.minusMonths(1) + "\""))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.errors[0].field").value("startDate"));
	}

	@Test
	void endingAnUndatedRunningStayWorksAndOpensItsReview() throws Exception {
		User owner = data.approved("Ending Owner", Role.LANDLORD);
		String id = added(owner, body(home(owner), ""));
		mvc.perform(post("/tenancies/" + id + "/end").header("Authorization", support.bearer(owner))
				.contentType(MediaType.APPLICATION_JSON).content("{\"endDate\": \"" + TODAY.minusDays(3) + "\"}"))
			.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ENDED"));
		reviewTenant(owner, id).andExpect(status().isCreated());
	}

	@Test
	void undatedStaysSortLastByStartDate() throws Exception {
		User owner = data.approved("Sorting Owner", Role.LANDLORD);
		Property home = home(owner);
		String undated = added(owner, body(home, ""));
		String dated = added(owner, body(home, "\"startDate\": \"" + TODAY.minusYears(2) + "\", \"endDate\": \""
			+ TODAY.minusYears(1) + "\""));
		for (String dir : new String[] {"asc", "desc"}) {
			mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
					.get("/me/tenancies?role=LANDLORD&sort=start," + dir).header("Authorization", support.bearer(owner)))
				.andExpect(jsonPath("$.items[0].id").value(dated))
				.andExpect(jsonPath("$.items[1].id").value(undated));
		}
	}

	// ----------------------------------------------------------- LT-10 deletion

	@Test
	void anOwnersAccountDeletionClearsTheTypedContact() throws Exception {
		User owner = data.approved("Leaving Owner", Role.LANDLORD);
		String id = added(owner, body(home(owner), "\"counterpartyName\": \"Kiran\", \"counterpartyEmail\": \"kiran-"
			+ UUID.randomUUID() + "@example.test\", \"counterpartyPhone\": \"" + phone() + "\""));
		em.flush();
		deletion.delete(new AuthenticatedUser(owner.getPublicId(), owner.getRoles(), false, Instant.now()), "DELETE");
		Tenancy row = stored(id);
		assertThat(row.getTenantName()).isNull();
		assertThat(row.getInviteEmail()).isNull();
		assertThat(row.getInvitePhoneHmac()).isNull();
		assertThat(row.getInvitePhoneLast4()).isNull();
	}

	private ResultActions getReview(User caller, String id) throws Exception {
		return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/reviews/" + id)
			.header("Authorization", support.bearer(caller)));
	}

	private ResultActions claim(User caller, String token) throws Exception {
		return mvc.perform(post("/tenancy-invites/claim").header("Authorization", support.bearer(caller))
			.contentType(MediaType.APPLICATION_JSON).content("{\"token\": \"" + token + "\"}"));
	}

}
