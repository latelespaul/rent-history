import { describe, expect, it } from "vitest"
import { checkTenancyForm, friendlyFieldError, isIndianMobile } from "./tenancyForm"

const EMPTY = { asLandlord: true, email: "", startDate: "", endDate: "", rent: "", deposit: "" }

describe("checkTenancyForm", () => {
  it("asks the owner for nothing: every field of Add a tenant is optional (S3)", () => {
    expect(checkTenancyForm(EMPTY)).toEqual({})
  })

  it("asks a tenant for the start date and the rent, and for no email", () => {
    expect(checkTenancyForm({ ...EMPTY, asLandlord: false })).toEqual({
      startDate: "Enter the start date.",
      initialRentInr: "Enter the monthly rent.",
    })
  })

  it("checks the owner's email and phone only when given", () => {
    const errors = checkTenancyForm({ ...EMPTY, email: "not-an-email", phone: "12345" })
    expect(errors.counterpartyEmail).toMatch(/valid email address/)
    expect(errors.counterpartyPhone).toMatch(/10-digit Indian mobile number/)
    expect(checkTenancyForm({ ...EMPTY, phone: "+91 98765-43210" })).toEqual({})
    expect(isIndianMobile("919876543210")).toBe(true)
    expect(isIndianMobile("5876543210")).toBe(false)
  })

  it("needs the move-out date of a dated stay they left, and a move-in date with a move-out one", () => {
    expect(
      checkTenancyForm({ ...EMPTY, startDate: "2025-01-01", livesThere: false }).endDate,
    ).toMatch(/moved out/)
    expect(checkTenancyForm({ ...EMPTY, livesThere: false })).toEqual({})
    expect(
      checkTenancyForm({ ...EMPTY, endDate: "2025-01-01", livesThere: false }).startDate,
    ).toMatch(/moved in too/)
  })

  it("passes a complete form", () => {
    expect(
      checkTenancyForm({
        ...EMPTY,
        email: "a@example.test",
        startDate: "2026-01-01",
        rent: "25,000",
        deposit: "",
      }),
    ).toEqual({})
  })

  it("explains a rent, deposit or end date it cannot use", () => {
    const errors = checkTenancyForm({
      ...EMPTY,
      email: "a@example.test",
      startDate: "2026-05-01",
      endDate: "2026-04-30",
      rent: "twenty thousand",
      deposit: "-5",
    })
    expect(errors.initialRentInr).toMatch(/whole number of rupees/)
    expect(errors.depositInr).toMatch(/whole number of rupees/)
    expect(errors.endDate).toBe("The end date must be on or after the start date.")
    expect(checkTenancyForm({ ...EMPTY, rent: "0" }).initialRentInr).toBe(
      "Enter a monthly rent above ₹0.",
    )
  })
})

describe("friendlyFieldError", () => {
  it("replaces raw bean-validation messages with the form's words", () => {
    expect(
      friendlyFieldError({ field: "startDate", code: "not_null", message: "must not be null" }),
    ).toBe("Enter the start date.")
    expect(
      friendlyFieldError({
        field: "counterpartyEmail",
        code: "email",
        message: "must be a well-formed email address",
      }),
    ).toBe("Enter a valid email address, like name@example.com, or leave it empty.")
    expect(
      friendlyFieldError({
        field: "initialRentInr",
        code: "max",
        message: "must be less than or equal to 10000000",
      }),
    ).toBe("That rent looks too high: check the number.")
    expect(
      friendlyFieldError({
        field: "depositInr",
        code: "max",
        message: "must be less than or equal to 100000000",
      }),
    ).toBe("That deposit looks too high: check the number.")
    expect(
      friendlyFieldError({ field: "initialRentInr", code: "min", message: "must be at least 1" }),
    ).toMatch(/whole number of rupees/)
  })

  it("keeps a message the API wrote for people", () => {
    const message = "Only the landlord names the other party."
    expect(friendlyFieldError({ field: "counterpartyEmail", code: "not_allowed", message })).toBe(
      message,
    )
    expect(friendlyFieldError({ field: "somethingElse", code: "not_null", message: "x" })).toBe("x")
  })
})
