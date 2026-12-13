import { expect, test } from "@playwright/test"
import { daysAgo, devLogin } from "./support"

// Click-test bug (a): the invite form showed the raw 422 "must not be null" under Start date and
// a generic "invalid fields" for a missing rent. Every problem now reads in plain words next to
// its field. Since landlord-adds-tenant S3 the old "Invite a tenant" link opens "Add a tenant",
// where every field is optional, so only a value the form cannot use is named.
test("the Add a tenant form names each wrong field in plain words [click-test (a): invite form errors]", async ({
  page,
}) => {
  await devLogin(page, "Demo Landlord BLR-1")
  await page.goto("/tenancies/new")
  await expect(page.getByRole("heading", { name: "Add a tenant" })).toBeVisible()
  const form = page.getByRole("form", { name: "Tenancy request" })
  const send = form.getByRole("button", { name: "Add tenant" })
  const raw = form.getByText(/must not be null|invalid fields|well-formed/i)

  // Every field is optional for the owner (S3).
  await expect(form.getByLabel(/Monthly rent/)).not.toHaveAttribute("aria-required", "true")
  await expect(form.getByLabel(/Tenant email/)).not.toHaveAttribute("aria-required", "true")

  await test.step("a rent, email and phone it cannot use", async () => {
    await form.getByLabel(/Tenant email/).fill("not-an-email")
    await form.getByLabel(/Tenant mobile number/).fill("12345")
    await form.getByLabel(/Monthly rent/).fill("twenty thousand")
    await send.click()
    await expect(form.getByText(/Enter a valid email address/)).toBeVisible()
    await expect(form.getByText(/10-digit Indian mobile number/)).toBeVisible()
    await expect(form.getByText(/whole number of rupees/)).toBeVisible()
    await expect(raw).toHaveCount(0)
    await expect(page).toHaveURL(/\/tenancies\/new/)
  })

  await test.step("a stay they left needs its move-out date once it has a move-in date", async () => {
    await form.getByLabel(/Tenant email/).fill("")
    await form.getByLabel(/Tenant mobile number/).fill("")
    await form.getByLabel(/Monthly rent/).fill("21000")
    await form.getByLabel(/Moved in/).fill(daysAgo(90))
    await form.getByTestId("tr-lives-there").uncheck()
    await send.click()
    await expect(form.getByText(/Enter when they moved out/)).toBeVisible()
    await expect(raw).toHaveCount(0)
    await expect(page).toHaveURL(/\/tenancies\/new/)
  })
})
