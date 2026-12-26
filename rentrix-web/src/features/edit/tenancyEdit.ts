import { checkStep, EMPTY_HOME, type HomeErrors } from "@/features/home/addHome"
import { wholeNumber } from "@/features/tenancy/labels"
import type { Tenancy, TenancyUpdate } from "@/types/api"

/** The edit form's fields, as the add-home tenancy step names them. */
export interface TenancyDraft {
  startDate: string
  stillLiving: boolean
  endDate: string
  rent: string
  deposit: string
  /** "I rent / rented it" or "I own it", as picked at add-home. */
  relation: "RENT" | "OWN"
  /**
   * The owner's private label and contact for a tenant they added (LT-9). The saved email and
   * phone are only ever shown masked, so an empty field here means "keep".
   */
  tenant?: { name: string; email: string; phone: string }
}

/** An owner's add (landlord-adds-tenant S3): dates, rent and contact are all optional. */
export function ownerAdd(t: Tenancy): boolean {
  return t.initiatedBy === "LANDLORD" && t.myRole === "LANDLORD"
}

export function tenancyDraft(t: Tenancy): TenancyDraft {
  const draft: TenancyDraft = {
    relation: t.myRole === "LANDLORD" ? "OWN" : "RENT",
    startDate: t.startDate ?? "",
    // An undated stay that ended has no end date (LT-12).
    stillLiving: t.startDate ? !t.endDate : t.status !== "ENDED",
    endDate: t.endDate ?? "",
    rent: t.initialRentInr === null ? "" : String(t.initialRentInr),
    deposit: t.depositInr === null ? "" : String(t.depositInr),
  }
  if (ownerAdd(t)) draft.tenant = { name: t.tenantLabel ?? "", email: "", phone: "" }
  return draft
}

/**
 * A tenant's own record may leave the rent out ("Rent not shared", D-142), and so may an owner's
 * add (S3); a tenant's request the owner confirmed needs it.
 */
export function rentOptional(t: Tenancy): boolean {
  return (t.initiatedBy === "TENANT" && !t.confirmedAt) || t.initiatedBy === "LANDLORD"
}

const EMAIL = /^[^\s@]+@[^\s@]+\.[^\s@]+$/

/** The add-home tenancy step's checks (D-156 reuses them), plus the rent when it is required. */
export function checkTenancyDraft(draft: TenancyDraft, t: Tenancy, today: string): HomeErrors {
  const undated = ownerAdd(t) && !draft.startDate
  const errors = undated
    ? checkStep(
        "tenancy",
        { ...EMPTY_HOME, ...draft, relation: "RENT", startDate: today, stillLiving: true },
        today,
      )
    : checkStep("tenancy", { ...EMPTY_HOME, ...draft, relation: "RENT" }, today)
  if (!errors.rent && !rentOptional(t) && wholeNumber(draft.rent) === undefined)
    errors.rent = "Enter the monthly rent."
  if (draft.tenant?.email.trim() && !EMAIL.test(draft.tenant.email.trim()))
    errors.tenantEmail = "Enter a valid email, like name@example.com, or leave it empty."
  return errors
}

export function toTenancyUpdate(draft: TenancyDraft): TenancyUpdate {
  const undated = !draft.startDate
  return {
    startDate: draft.startDate || null,
    endDate: undated || draft.stillLiving || !draft.endDate ? null : draft.endDate,
    initialRentInr: wholeNumber(draft.rent) ?? null,
    depositInr: wholeNumber(draft.deposit) ?? null,
    relation: draft.relation,
    ...(draft.tenant
      ? {
          tenant: {
            name: draft.tenant.name.trim(),
            ...(draft.tenant.email.trim() ? { email: draft.tenant.email.trim() } : {}),
            ...(draft.tenant.phone.trim() ? { phone: draft.tenant.phone.trim() } : {}),
          },
        }
      : {}),
  }
}

/** Whether the draft switches the caller's role on the home (D-156): it then removes the tenancy. */
export function switchesRole(draft: TenancyDraft, t: Tenancy): boolean {
  return draft.relation !== tenancyDraft(t).relation
}

/** The API names the fields of `PATCH /tenancies/{id}`; the form shows them by its own keys. */
export function tenancyErrorKey(field: string): string {
  if (field === "initialRentInr") return "rent"
  if (field === "depositInr") return "deposit"
  if (field === "startDate" || field === "endDate") return field
  if (field === "tenant.email") return "tenantEmail"
  if (field === "tenant.phone") return "tenantPhone"
  return "form"
}
