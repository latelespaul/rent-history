package com.rentrix.rentrixserver.tenancy;

import com.rentrix.rentrixserver.common.error.ApiProblem;
import com.rentrix.rentrixserver.identity.IdHasher;
import com.rentrix.rentrixserver.identity.IdentityService;
import com.rentrix.rentrixserver.identity.IdentityStatus;
import com.rentrix.rentrixserver.identity.IdentityVerification;
import com.rentrix.rentrixserver.identity.IdentityVerificationRepository;
import com.rentrix.rentrixserver.identity.PhoneOtpService;
import com.rentrix.rentrixserver.property.UnclaimedLandlord;
import com.rentrix.rentrixserver.user.User;
import com.rentrix.rentrixserver.user.UserRepository;
import com.rentrix.rentrixserver.user.UserStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * The tenant an owner names when they add a stay (landlord-adds-tenant §4.1, LT-2, LT-3). What the owner typed stays
 * private: the email lower-case, the phone only as an HMAC with {@code ID_HASH_KEY} and its last 4 digits, the name as
 * a label. It is used only to find the tenant's account, silently: exactly one active account with that
 * <em>verified</em> email or phone, the two never pointing at different accounts, never the owner, a deleted or
 * suspended account or the unclaimed-homes account. Nothing here is ever logged.
 */
@Component
@RequiredArgsConstructor
public class TenantMatcher {
	
	private final UserRepository users;
	private final IdentityVerificationRepository checks;
	private final IdHasher hasher;
	
	/** The owner's typed contact, normalised; any field may be null. */
	public record Contact(String name, String email, String phoneHmac, String phoneLast4) {
		
		static final Contact NONE = new Contact(null, null, null, null);
		
		public boolean reachable() {
			return email != null || phoneHmac != null;
		}
		
		/** {@code +91 XXXXXX3210}, or null. */
		public static String maskPhone(String last4) {
			return last4 == null ? null : "+91 XXXXXX" + last4;
		}
		
	}
	
	/** Whether the phone field can be offered: without {@code ID_HASH_KEY} no phone is kept (D-138). */
	public boolean phoneAvailable() {
		return hasher.available();
	}
	
	/**
	 * Parses what the owner typed. A phone that is not an Indian mobile number, or any phone while no hash key is set,
	 * adds a field error under {@code prefix + "Phone"} / {@code prefix + "phone"} as the request names it.
	 */
	public Contact contact(String name, String email, String phone, String phoneField,
		List<ApiProblem.FieldError> errors) {
		String label = name == null || name.isBlank() ? null : name.trim();
		String mail = email == null || email.isBlank() ? null : email.trim().toLowerCase(Locale.ROOT);
		String hmac = null;
		String last4 = null;
		if (phone != null && !phone.isBlank()) {
			Optional<String> e164 = PhoneOtpService.normalisePhone(phone);
			if (e164.isEmpty()) {
				errors.add(new ApiProblem.FieldError(phoneField, "invalid",
					"Enter a 10-digit Indian mobile number, or leave it empty."));
			} else if (!hasher.available()) {
				errors.add(new ApiProblem.FieldError(phoneField, "not_available",
					"Adding a phone number is not available yet. Leave it empty."));
			} else {
				hmac = hasher.hmac(e164.get());
				last4 = e164.get().substring(e164.get().length() - 4);
			}
		}
		return new Contact(label, mail, hmac, last4);
	}
	
	/** The owner typed their own email or verified phone ({@code 422 invite_self}). */
	public boolean isOwn(Contact contact, User owner) {
		return contact.email() != null && contact.email().equals(normalise(owner.getEmail()))
			|| contact.phoneHmac() != null && phoneOf(owner).filter(own -> IdHasher.same(own, contact.phoneHmac())).isPresent();
	}
	
	/**
	 * The one account the contact names, or empty (LT-3): the verified email's account and the verified phone's only
	 * account must not differ; two accounts on one phone (the {@code DUPLICATE_PHONE} case) link nobody.
	 */
	public Optional<User> match(Contact contact, User owner) {
		User byEmail = contact.email() == null ? null : users.findByEmail(contact.email())
			.filter(user -> user.getEmailVerifiedAt() != null && !deleted(user))
			.orElse(null);
		List<User> byPhone = contact.phoneHmac() == null ? List.of()
			: checks.findUsersWithVerifiedValue(IdentityService.PHONE_METHODS, contact.phoneHmac(), UserStatus.DELETED)
				.stream().filter(user -> !deleted(user)).distinct().toList();
		if (byPhone.size() > 1) {
			return Optional.empty();
		}
		User phoneUser = byPhone.isEmpty() ? null : byPhone.getFirst();
		if (byEmail != null && phoneUser != null && !byEmail.getId().equals(phoneUser.getId())) {
			return Optional.empty();
		}
		return Optional.ofNullable(byEmail != null ? byEmail : phoneUser).filter(user -> linkable(user, owner));
	}
	
	/** Whether {@code user}'s verified email or verified phone is the contact's: the dedupe of LT-8. */
	public boolean names(Contact contact, User user) {
		if (user == null || deleted(user)) {
			return false;
		}
		boolean email = contact.email() != null && user.getEmailVerifiedAt() != null
			&& contact.email().equals(normalise(user.getEmail()));
		return email || contact.phoneHmac() != null
			&& phoneOf(user).filter(own -> IdHasher.same(own, contact.phoneHmac())).isPresent();
	}
	
	private Optional<String> phoneOf(User user) {
		if (user.getId() == null) {
			return Optional.empty();
		}
		return IdentityService.PHONE_METHODS.stream()
			.map(method -> checks.findByUserAndMethod(user, method))
			.flatMap(Optional::stream)
			.filter(check -> check.getStatus() == IdentityStatus.VERIFIED)
			.map(IdentityVerification::getValueHmac)
			.filter(Objects::nonNull)
			.findFirst();
	}
	
	private static boolean linkable(User user, User owner) {
		return user.getStatus() == UserStatus.ACTIVE && !user.getId().equals(owner.getId()) && !UnclaimedLandlord.is(user);
	}
	
	private static boolean deleted(User user) {
		return user.getStatus() == UserStatus.DELETED || user.getDeletedAt() != null;
	}
	
	private static String normalise(String email) {
		return email == null || email.isBlank() ? null : email.trim().toLowerCase(Locale.ROOT);
	}
	
}
