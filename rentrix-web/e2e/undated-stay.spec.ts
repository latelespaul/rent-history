import { expect, test } from "@playwright/test"
import { addTenant, noSidewaysScroll, shot, signInAsOwner } from "./ownerTenant"

/**
 * An undated stay (landlord-adds-tenant LT-12) at 390 px: an owner adds a tenant with no dates;
 * its card, tenancy page and edit page render "Dates not given", with no page error and no
 * sideways scroll.
 */
test("an undated stay renders Dates not given on its card, page and edit page", async ({
  page,
}, testInfo) => {
  test.skip(testInfo.project.name !== "mobile", "the 390 px phone layout only")
  const errors: string[] = []
  page.on("pageerror", (error) => errors.push(error.message))
  const name = `Undated ${Date.now().toString(36)}`

  await signInAsOwner(page)
  const id = await addTenant(page, { name })

  await test.step("the tenancy page", async () => {
    await expect(page.getByText("Dates not given")).toBeVisible()
    await expect(page.getByText(/Since/)).toHaveCount(0)
    await noSidewaysScroll(page)
    await shot(page, testInfo, "01-tenancy-page")
  })

  await test.step("the card in My tenancies", async () => {
    await page.goto("/me/tenancies")
    const card = page.getByRole("article").filter({ hasText: `Tenant ${name}` })
    await expect(card.getByText("Dates not given")).toBeVisible()
    await noSidewaysScroll(page)
    await shot(page, testInfo, "02-card")
  })

  await test.step("the edit page", async () => {
    await page.goto(`/tenancies/${id}/edit`)
    await expect(page.getByTestId("edit-tenancy-form")).toBeVisible()
    await expect(page.getByTestId("et-dates-not-given")).toContainText("Dates not given")
    await expect(page.getByLabel(/^Name$/)).toHaveValue(name)
    await noSidewaysScroll(page)
    await shot(page, testInfo, "03-edit")
  })

  expect(errors, "no page error").toEqual([])
})
