import { expect, test } from "@playwright/test"
import {
  addTenant,
  asPageUser,
  noSidewaysScroll,
  shot,
  signInAsOwner,
  signInAsTenant,
} from "./ownerTenant"

/**
 * An owner adds a tenant (landlord-adds-tenant S3, SYSTEM_DESIGN D-176) at 390 px: every field is
 * optional, the stay stands at once, and the contact links the tenant's account silently. The
 * owner never learns whether it matched ("Not linked yet") until the tenant answers "Yes, I
 * rented it"; "Not me" unlinks. The old "Invite a tenant" link, /tenancies/new, opens the form.
 * Each run makes its own tenants (random keys), so reruns on one stack do not meet each other.
 */
test("an owner adds a tenant; the tenant confirms or says Not me", async ({ page }, testInfo) => {
  test.skip(testInfo.project.name !== "mobile", "the 390 px phone layout only")
  test.setTimeout(testInfo.timeout * 3)
  const tag = Date.now().toString(36)
  const yesKey = `aty${tag}`
  const noKey = `atn${tag}`

  // The tenants already have accounts, as when the owner types a known email.
  const yesEmail = await signInAsTenant(page, yesKey)
  const noEmail = await signInAsTenant(page, noKey)

  await test.step("no contact and no dates: it stands at once, Not linked yet", async () => {
    await signInAsOwner(page)
    await addTenant(page)
    await expect(page.getByRole("heading", { level: 1 }).getByText("Active")).toBeVisible()
    await expect(page.getByTestId("tenancy-link-state")).toHaveText("Not linked yet")
    await expect(page.getByText("Dates not given")).toBeVisible()
    await expect(page.getByTestId("tenancy-not-verified")).toBeVisible()
    await noSidewaysScroll(page)
    await shot(page, testInfo, "01-added-bare")
  })

  let yesId = ""
  await test.step("a known tenant's email: the owner still sees only the masked email", async () => {
    yesId = await addTenant(page, { name: "Asha", email: yesEmail })
    await expect(page.getByTestId("tenancy-contact")).toContainText("n***@e***.test")
    await expect(page.getByTestId("tenancy-contact")).not.toContainText(yesEmail)
    await expect(page.getByTestId("tenancy-link-state")).toHaveText("Not linked yet")
    await expect(page.getByText(/Tenant Asha/)).toBeVisible()
    await noSidewaysScroll(page)
    await shot(page, testInfo, "02-added-with-email")
  })

  await test.step("the tenant sees Is this you? and answers Yes, I rented it", async () => {
    await signInAsTenant(page, yesKey)
    await page.goto("/me/tenancies")
    const card = page
      .getByRole("region", { name: /needs your action/i })
      .getByRole("article")
      .filter({ has: page.getByTestId("is-this-you") })
    await expect(card.getByTestId("is-this-you")).toContainText("Asha")
    await noSidewaysScroll(page)
    await shot(page, testInfo, "03-is-this-you")
    await card.getByRole("button", { name: "Yes, I rented it" }).click()
    await expect(page.getByTestId("is-this-you")).toHaveCount(0)
  })

  await test.step("the owner now sees Tenant confirmed and the tenant's short name", async () => {
    await signInAsOwner(page, `/tenancies/${yesId}`)
    await expect(page.getByTestId("tenancy-link-state")).toHaveText("Tenant confirmed")
    await expect(page.getByText("Tenant New U.")).toBeVisible()
    await expect(page.getByTestId("tenancy-contact")).toHaveCount(0)
    await shot(page, testInfo, "04-tenant-confirmed")
  })

  let noId = ""
  await test.step("Not me unlinks the stay from the wrong person", async () => {
    noId = await addTenant(page, { email: noEmail })
    await signInAsTenant(page, noKey)
    await page.goto("/me/tenancies")
    const box = page.getByRole("region", { name: /needs your action/i }).getByTestId("is-this-you")
    await expect(box).toBeVisible()
    await box.getByRole("button", { name: "Not me" }).click()
    await expect(page.getByTestId("is-this-you")).toHaveCount(0)
    const api = await asPageUser(page)
    expect((await api.get(`/tenancies/${noId}`)).status()).toBe(404)
    await signInAsOwner(page, `/tenancies/${noId}`)
    await expect(page.getByTestId("tenancy-link-state")).toHaveText("Not linked yet")
    await shot(page, testInfo, "05-after-not-me")
  })
})
