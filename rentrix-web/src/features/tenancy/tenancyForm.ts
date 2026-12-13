import type { ProblemFieldError } from "@/types/api"
import { wholeNumber } from "./labels"

/** The request fields of the tenancy form, as the API names them in field errors. */
export type TenancyField =
  | "propertyId"
  | "counterpartyEmail"
  | "counterpartyPhone"
  | "counterpartyName"
  | "startDate"
  | "endDate"
  | "initialRentInr"
  | "depositInr"

export type TenancyFieldErrors = Partial<Record<TenancyField, string>>

export interface TenancyFormValues {
  /**
   * The owner adds a tenant with every field optional (landlord-adds-tenant S3); a tenant names
   * nobody and gives the start date and rent.
   */
  asLandlord: boolean
  email: string
  /** The owner's "Mobile number" (optional). */
  phone?: string
  startDate: string
  endDate: string
  /** "They still live here" on the owner's form; true when absent. */
  livesThere?: boolean
  rent: string
  deposit: string
}

const EMAIL = /^[^\s@]+@[^\s@]+\.[^\s@]+$/

/** An Indian mobile number as the API accepts it: 10 digits, optionally after +91 or 91. */
export function isIndianMobile(value: string): boolean {
  const digits = value.replace(/[\s().-]/g, "")
  return /^(\+?91)?[6-9]\d{9}$/.test(digits)
}

const RENT_NUMBER = "Enter the rent as a whole number of rupees, like 25000."
const DEPOSIT_NUMBER = "Enter the deposit as a whole number of rupees, or leave it empty."

/** Client checks before sending; the API's own checks stay the source of truth (D-60). */
export function checkTenancyForm(values: TenancyFormValues): TenancyFieldErrors {
  const errors: TenancyFieldErrors = {}
  const owner = values.asLandlord
  const email = values.email.trim()
  if (owner && email && !EMAIL.test(email)) {
    errors.counterpartyEmail = FIELD_COPY.counterpartyEmail.invalid
  }
  if (owner && values.phone?.trim() && !isIndianMobile(values.phone)) {
    errors.counterpartyPhone = FIELD_COPY.counterpartyPhone.invalid
  }
  if (!owner && !values.startDate) errors.startDate = "Enter the start date."
  // The owner's dates are optional; an end date needs a start date (LT-12).
  const leftOn = owner && values.livesThere === false
  if (owner && !values.startDate && leftOn && values.endDate) {
    errors.startDate = "Enter when they moved in too, or leave both dates empty."
  }
  if (values.startDate && values.endDate && values.endDate < values.startDate) {
    errors.endDate = "The end date must be on or after the start date."
  }
  if (leftOn && values.startDate && !values.endDate) {
    errors.endDate = "Enter when they moved out, or tick “They still live here”."
  }
  const rent = wholeNumber(values.rent)
  if (rent === undefined) {
    if (!owner) errors.initialRentInr = "Enter the monthly rent."
  } else if (Number.isNaN(rent)) errors.initialRentInr = RENT_NUMBER
  else if (rent < 1) errors.initialRentInr = "Enter a monthly rent above ₹0."
  const deposit = wholeNumber(values.deposit)
  if (deposit !== undefined && (Number.isNaN(deposit) || deposit < 0)) {
    errors.depositInr = DEPOSIT_NUMBER
  }
  return errors
}

/** Plain words for the bean-validation codes the API sends per field (`not_null`, `email`, …). */
const FIELD_COPY: Record<TenancyField, { missing: string; invalid: string; tooHigh?: string }> = {
  propertyId: { missing: "Pick the home.", invalid: "Pick the home again." },
  counterpartyEmail: {
    missing: "Enter the tenant's email address.",
    invalid: "Enter a valid email address, like name@example.com, or leave it empty.",
  },
  counterpartyPhone: {
    missing: "Enter a 10-digit mobile number, or leave it empty.",
    invalid: "Enter a 10-digit Indian mobile number, like 98765 43210, or leave it empty.",
  },
  counterpartyName: {
    missing: "Enter a name, or leave it empty.",
    invalid: "Keep the name under 80 characters.",
  },
  startDate: { missing: "Enter the start date.", invalid: "Enter a valid start date." },
  endDate: {
    missing: "Enter the end date.",
    invalid: "Enter a valid end date, or leave it empty.",
  },
  initialRentInr: {
    missing: "Enter the monthly rent.",
    invalid: RENT_NUMBER,
    tooHigh: "That rent looks too high: check the number.",
  },
  depositInr: {
    missing: DEPOSIT_NUMBER,
    invalid: DEPOSIT_NUMBER,
    tooHigh: "That deposit looks too high: check the number.",
  },
}

const MISSING_CODES = new Set(["not_null", "not_blank", "not_empty", "required"])
const VALIDATION_CODES = new Set([
  ...MISSING_CODES,
  "email",
  "size",
  "min",
  "max",
  "positive",
  "positive_or_zero",
  "past",
  "past_or_present",
  "pattern",
  "invalid",
])

/**
 * The message to show under a field for an API field error. Bean-validation messages ("must not
 * be null") are replaced by the form's own words; a rule the API explains itself (e.g.
 * `not_allowed`) keeps the API's message.
 */
export function friendlyFieldError(error: ProblemFieldError): string {
  const copy = FIELD_COPY[error.field as TenancyField]
  if (!copy || !VALIDATION_CODES.has(error.code)) return error.message
  if (MISSING_CODES.has(error.code)) return copy.missing
  if (error.code === "max" && copy.tooHigh) return copy.tooHigh
  return copy.invalid
}
