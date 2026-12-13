package com.rentrix.rentrixserver.review;

import com.rentrix.rentrixserver.tenancy.Tenancy;
import com.rentrix.rentrixserver.tenancy.TenancyStatus;

import java.time.LocalDate;

/**
 * D-39 review window of a confirmed tenancy: it opens once the tenancy has been {@code ACTIVE} for
 * {@value #OPENS_AFTER_DAYS} days or when it ends, whichever is first, and never closes (open model, firstmate
 * 2026-11-23). An undated stay (landlord-adds-tenant LT-12) is open once it has ended; while it runs it needs a
 * move-in month first ({@link #needsStartDate}), since its 60 days count from that month.
 */
public final class ReviewWindow {
	
	public static final int OPENS_AFTER_DAYS = 60;
	
	private ReviewWindow() {
	}
	
	public static boolean confirmed(Tenancy tenancy) {
		return tenancy.getStatus() == TenancyStatus.ACTIVE || tenancy.getStatus() == TenancyStatus.ENDED;
	}
	
	/** A running stay with no start date: its review waits for a move-in month ({@code 422 start_date_required}). */
	public static boolean needsStartDate(Tenancy tenancy) {
		return tenancy.getStartDate() == null && tenancy.getStatus() != TenancyStatus.ENDED;
	}
	
	/** The first day reviews may be written; {@link LocalDate#MIN} for an undated stay that has ended (LT-12). */
	public static LocalDate opensOn(Tenancy tenancy) {
		if (tenancy.getStartDate() == null) {
			return tenancy.getStatus() == TenancyStatus.ENDED ? LocalDate.MIN : LocalDate.MAX;
		}
		LocalDate afterSixtyDays = tenancy.getStartDate().plusDays(OPENS_AFTER_DAYS);
		LocalDate end = tenancy.getStatus() == TenancyStatus.ENDED ? tenancy.getEndDate() : null;
		return end != null && end.isBefore(afterSixtyDays) ? end : afterSixtyDays;
	}
	
	public static boolean isOpen(Tenancy tenancy, LocalDate today) {
		return confirmed(tenancy) && !needsStartDate(tenancy) && !today.isBefore(opensOn(tenancy));
	}
	
}
