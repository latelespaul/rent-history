package com.rentrix.rentrixserver.tenancy.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.util.UUID;

/**
 * {@code POST /tenancies} (§12.2). The caller's side follows from the property. Its owner adds a tenant (LT-1): every
 * field is optional ({@code counterpartyName}, {@code counterpartyEmail}, {@code counterpartyPhone}, the dates and the
 * rent); the contact is private and used only to link the tenant's account (LT-2, LT-3). {@code livesThere} is the
 * form's "They still live here": {@code false} on an undated add gives an {@code ENDED} stay with no end date (LT-12).
 * Anyone else is the tenant, names nobody and gives the start date. {@code endDate} only for a tenancy that has ended.
 */
public record CreateTenancyRequest(
	@NotNull UUID propertyId,
	@Email @Size(max = 320) String counterpartyEmail,
	/** Required on the tenant's side; optional on the owner's add (LT-12). */
	LocalDate startDate,
	LocalDate endDate,
	/** Optional on the owner's add and on a tenant's own record; required on a tenant's request to a landlord. */
	@Min(1) @Max(TenancyLimits.MAX_RENT_INR) Long initialRentInr,
	@Min(0) @Max(TenancyLimits.MAX_DEPOSIT_INR) Long depositInr,
	@Size(max = 32) String counterpartyPhone,
	@Size(max = TenancyLimits.MAX_TENANT_NAME) String counterpartyName,
	Boolean livesThere
) {
	
	/** A tenant's request or own record: no contact, no {@code livesThere}. */
	public CreateTenancyRequest(UUID propertyId, String counterpartyEmail, LocalDate startDate, LocalDate endDate,
		Long initialRentInr, Long depositInr) {
		this(propertyId, counterpartyEmail, startDate, endDate, initialRentInr, depositInr, null, null, null);
	}
	
}
