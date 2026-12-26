import { describe, expect, it } from "vitest"
import type { Tenancy } from "@/types/api"
import { counterparty, linkLabel, rentChangeMonths, rentLine } from "./labels"

describe("rentChangeMonths", () => {
  it("opens an ended tenancy on its last month, inside the tenancy period", () => {
    expect(
      rentChangeMonths({ startDate: "2013-04-01", endDate: "2014-03-31" }, "2026-11-23"),
    ).toEqual({ min: "2013-04", max: "2014-03", initial: "2014-03" })
  })

  it("opens a running tenancy on this month", () => {
    expect(rentChangeMonths({ startDate: "2024-04-01", endDate: null }, "2026-11-23")).toEqual({
      min: "2024-04",
      max: "2026-11",
      initial: "2026-11",
    })
  })

  it("opens a tenancy that starts after this month on its start month", () => {
    expect(rentChangeMonths({ startDate: "2027-01-01", endDate: null }, "2026-11-23")).toEqual({
      min: "2027-01",
      max: "2027-01",
      initial: "2027-01",
    })
  })
})

describe("an owner's add (landlord-adds-tenant S3)", () => {
  const added = {
    myRole: "LANDLORD",
    tenant: null,
    tenantLabel: "Priya S.",
    inviteEmail: "p***@g***.com",
    linkState: "WAITING",
    startDate: null,
    endDate: null,
    status: "ACTIVE",
    currentRentInr: 25000,
    currentRentFrom: null,
    initialRentInr: 25000,
  } as unknown as Tenancy

  it("shows the owner's label and Not linked yet, never who matched", () => {
    expect(counterparty(added)).toBe("Tenant Priya S.")
    expect(linkLabel(added)).toBe("Not linked yet")
    expect(linkLabel({ ...added, linkState: "CONFIRMED" })).toBe("Tenant confirmed")
    expect(linkLabel({ ...added, myRole: "TENANT" })).toBeNull()
  })

  it("reads a rent with no from-month when undated", () => {
    expect(rentLine(added)).toBe("Current rent ₹25,000 / month")
  })
})
