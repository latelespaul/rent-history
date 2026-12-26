import type { TenancyStatus } from "@/types/api"

/** The server's D-39 window: it opens 60 days after moving in (or at moving out) and never closes. */
export const OPENS_AFTER_DAYS = 60

export type ReviewWindow =
  | { state: "open" }
  | { state: "not_yet"; opens: string }
  | { state: "none" }
  /** A running stay with no move-in date: the review form asks for the month first (LT-12). */
  | { state: "needs_start" }

function plusDays(date: string, days: number): string {
  const d = new Date(`${date.slice(0, 10)}T00:00:00Z`)
  d.setUTCDate(d.getUTCDate() + days)
  return d.toISOString().slice(0, 10)
}

/** Whether a tenancy can be reviewed on `today` (`YYYY-MM-DD`), as `ReviewWindow.isOpen` decides. */
export function reviewWindow(
  tenancy: { status: TenancyStatus; startDate: string | null; endDate?: string | null },
  today: string,
): ReviewWindow {
  if (tenancy.status !== "ACTIVE" && tenancy.status !== "ENDED") return { state: "none" }
  // An undated stay is open once it has ended, and needs a move-in month while it runs (LT-12).
  if (!tenancy.startDate)
    return tenancy.status === "ENDED" ? { state: "open" } : { state: "needs_start" }
  const end = tenancy.status === "ENDED" && tenancy.endDate ? tenancy.endDate.slice(0, 10) : null
  const afterSixty = plusDays(tenancy.startDate, OPENS_AFTER_DAYS)
  const opens = end && end < afterSixty ? end : afterSixty
  if (today < opens) return { state: "not_yet", opens }
  return { state: "open" }
}
