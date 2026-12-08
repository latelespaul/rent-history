package com.rentrix.rentrixserver.tenancy.dto;

import com.rentrix.rentrixserver.home.HomeRelation;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;

/**
 * {@code PATCH /tenancies/{id}} (D-156): the creator's corrected period, rent and deposit; the whole set replaces the
 * old values. {@code endDate} null means the tenancy is still current. {@code initialRentInr} may be null only on a
 * tenant's own one-sided record ("Rent not shared"), as on create. {@code relation} is the role picked at add-home;
 * {@code OWN} on a tenant's own record of a home they added makes the home theirs and cancels the tenancy, and the
 * other fields are then ignored. Left out, the role stays. {@code startDate} may stay empty only on an owner's add
 * (LT-12). {@code tenant} is the owner's private label and contact for the tenant they added (LT-9); left out, they
 * stay. Inside it, a field left out stays and a blank one clears it.
 */
public record UpdateTenancyRequest(
	LocalDate startDate,
	LocalDate endDate,
	@Min(1) @Max(TenancyLimits.MAX_RENT_INR) Long initialRentInr,
	@Min(0) @Max(TenancyLimits.MAX_DEPOSIT_INR) Long depositInr,
	HomeRelation relation,
	@Valid TenantContact tenant
) {
	
	public UpdateTenancyRequest(LocalDate startDate, LocalDate endDate, Long initialRentInr, Long depositInr,
		HomeRelation relation) {
		this(startDate, endDate, initialRentInr, depositInr, relation, null);
	}
	
	/** The tenant as the owner names them (LT-2): each field optional. */
	public record TenantContact(
		@Size(max = TenancyLimits.MAX_TENANT_NAME) String name,
		@Email @Size(max = 320) String email,
		@Size(max = 32) String phone
	) {
	}
	
}
