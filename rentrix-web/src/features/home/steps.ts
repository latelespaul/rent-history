import { today } from "@/features/tenancy/labels"
import { reviewWindow } from "@/features/tenancy/reviewWindow"
import type { Tenancy } from "@/types/api"

/** The optional next steps after adding a home (captain 2026-11-23 14:53): review, agreement. */

/** True once the tenancy is backed by a checked rental agreement (D-91). */
export function agreementDone(tenancy: Pick<Tenancy, "evidenceLevel">): boolean {
  return tenancy.evidenceLevel === "DOCUMENT"
}

/**
 * Whether the "Rate and review" step is still open: not written yet (the window never closes).
 * A stay an owner added waits for the tenant's "Yes, I rented it" first (LT-4), and an undated
 * running one for its move-in month (LT-12).
 */
export function reviewStepOpen(tenancy: Tenancy): boolean {
  if (tenancy.initiatedBy === "LANDLORD" && !tenancy.confirmedAt) return false
  const state = reviewWindow(tenancy, today()).state
  return !tenancy.reviewed && state !== "none" && state !== "needs_start"
}

/**
 * How many optional steps are left for the tenant's own record (captain 2026-11-23 14:53). Zero
 * for anyone else's tenancy. Only the review counts: the agreement card is a "Coming soon"
 * placeholder until the agreement upload (PR #62) replaces it, and a step nobody can finish must
 * not keep a prompt open. When #62 counts the agreement again, `agreementDone` must also be true
 * for a tenancy the team verified (`verification_status = VERIFIED`, the green tick), which
 * `TenancyView` does not expose yet.
 */
export function stepsLeft(tenancy: Tenancy): number {
  if (tenancy.myRole !== "TENANT") return 0
  if (tenancy.status !== "ACTIVE" && tenancy.status !== "ENDED") return 0
  return reviewStepOpen(tenancy) ? 1 : 0
}

/** "2 optional steps left" */
export function stepsLeftLabel(n: number): string {
  return `${n} optional ${n === 1 ? "step" : "steps"} left`
}
