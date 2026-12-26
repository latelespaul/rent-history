import { expect, type Page, type TestInfo } from "@playwright/test"
import { apiBaseUrl, devLogin } from "./support"

/**
 * Shared steps of the landlord-adds-tenant S3 specs (add-tenant, tenant-review-backing,
 * undated-stay). Screenshots go to the test output, at 390 px.
 */

/** The seed owner of the Demo Orchard flats, seeded without tenancies (owner-reviews-tenant). */
export const OWNER = "Demo Landlord BLR-2"
export const HOME = "Demo Orchard"

export async function shot(page: Page, testInfo: TestInfo, name: string) {
  await page.screenshot({ path: testInfo.outputPath(`${name}.png`), fullPage: true })
}

export async function noSidewaysScroll(page: Page) {
  const fits = await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)
  expect(fits, "no horizontal scroll").toBe(true)
}

/**
 * Signs the page in as the dev account behind `key` (`POST /auth/dev-login/new`: email
 * `new-user-<key>@example.test`, verified), onboarded as a tenant on first use. The refresh
 * cookie lands in the page's own cookie jar, so the app opens signed in as that account.
 */
export async function signInAsTenant(page: Page, key: string): Promise<string> {
  await page.context().clearCookies()
  if (page.url() === "about:blank") await page.goto("/")
  const base = await apiBaseUrl(page)
  const login = await page.request.post(`${base}/auth/dev-login/new`, { data: { key } })
  expect(login.ok(), `dev login: HTTP ${login.status()}`).toBe(true)
  const session = (await login.json()) as { accessToken: string; user: { roles: string[] } }
  if (!session.user.roles.includes("TENANT")) {
    const onboarded = await page.request.post(`${base}/me/onboarding`, {
      headers: { Authorization: `Bearer ${session.accessToken}` },
      data: { roles: ["TENANT"], homeCity: "BLR", acceptTerms: true },
    })
    expect(onboarded.ok(), `onboarding: HTTP ${onboarded.status()}`).toBe(true)
  }
  return `new-user-${key}@example.test`
}

/** Signs in as the seed owner, in Owner mode. */
export async function signInAsOwner(page: Page, next = "/me/tenancies") {
  await page.context().clearCookies()
  await devLogin(page, OWNER, next)
  const mode = page.getByRole("banner").getByRole("group", { name: "Mode" })
  const owner = mode.getByRole("button", { name: "Owner" })
  if (await owner.isVisible()) await owner.click()
  if (!page.url().endsWith(next)) await page.goto(next)
}

/**
 * "Add a tenant" on a Demo Orchard flat with what is given; every field is optional. Returns the
 * new tenancy's id from the page it lands on.
 */
export async function addTenant(
  page: Page,
  fields: { name?: string; email?: string; leftAlready?: boolean } = {},
): Promise<string> {
  await page.goto("/tenancies/new")
  await expect(page.getByRole("heading", { name: "Add a tenant" })).toBeVisible()
  const form = page.getByRole("form", { name: "Tenancy request" })
  const property = form.getByLabel("Property")
  const value = await property.locator("option", { hasText: HOME }).first().getAttribute("value")
  await property.selectOption(value ?? "")
  if (fields.name) await form.getByLabel(/Tenant's name/).fill(fields.name)
  if (fields.email) await form.getByLabel(/Tenant email/).fill(fields.email)
  if (fields.leftAlready) await form.getByTestId("tr-lives-there").uncheck()
  await form.getByRole("button", { name: "Add tenant" }).click()
  await expect(page).toHaveURL(/\/tenancies\/(?!new$)[^/?]+$/)
  return new URL(page.url()).pathname.split("/").pop()!
}

/** An API call as the page's signed-in user (a fresh access token from the refresh cookie). */
export async function asPageUser(page: Page) {
  const base = await apiBaseUrl(page)
  const refreshed = await page.request.post(`${base}/auth/refresh`)
  expect(refreshed.ok(), `refresh: HTTP ${refreshed.status()}`).toBe(true)
  const { accessToken } = (await refreshed.json()) as { accessToken: string }
  const headers = { Authorization: `Bearer ${accessToken}` }
  return {
    get: (path: string) => page.request.get(`${base}${path}`, { headers }),
    post: (path: string, data?: unknown) => page.request.post(`${base}${path}`, { headers, data }),
  }
}
