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
 * LT-7 (landlord-adds-tenant S3) at 390 px: an owner's review of a tenant publishes only once the
 * tenant stands behind the stay. The owner adds a tenant who has not confirmed and reviews them:
 * it waits, and the tenant's side shows nothing of it. After "Yes, I rented it" the tenant still
 * sees nothing (D-175); when the tenant reviews the owner, both publish (D-46). The 14-day path is
 * an API test (OwnerAddsTenantApiTest).
 */
test("an owner's review of a tenant waits until the tenant backs the stay", async ({
  page,
}, testInfo) => {
  test.skip(testInfo.project.name !== "mobile", "the 390 px phone layout only")
  test.setTimeout(testInfo.timeout * 3)
  const key = `trb${Date.now().toString(36)}`
  const comment = `Paid on time and kept the flat clean ${key}.`
  const email = await signInAsTenant(page, key)

  let id = ""
  await test.step("the owner adds the tenant (they moved out) and reviews them", async () => {
    await signInAsOwner(page)
    id = await addTenant(page, { email, leftAlready: true })
    await expect(page.getByRole("heading", { level: 1 }).getByText("Ended")).toBeVisible()
    await page.goto(`/tenancies/${id}/review`)
    const step = page.getByTestId("review-step")
    await expect(step).toHaveAttribute("data-section", "stay")
    await expect(page.getByTestId("review-period")).toContainText("Dates not given")
    await page.getByTestId("review-next").click()
    await expect(step).toHaveAttribute("data-section", "tenant")
    await page.getByTestId("rate-RENT_ON_TIME-5").click()
    await page.getByLabel(/anything else about the tenant/i).fill(comment)
    await page.getByTestId("review-next").click()
    await expect(step).toHaveAttribute("data-section", "overall")
    await page.getByTestId("review-next").click()
    await expect(step).toHaveAttribute("data-section", "check")
    const answer = page.waitForResponse(
      (r) => r.request().method() === "POST" && /\/review-form$/.test(new URL(r.url()).pathname),
    )
    await page.getByTestId("review-submit").click()
    const written = (await (await answer).json()) as { tenant?: { status: string } }
    expect(written.tenant?.status).toBe("AWAITING_REVEAL")
    await noSidewaysScroll(page)
    await shot(page, testInfo, "01-owner-review-waits")
  })

  const noneForTenant = async () => {
    const api = await asPageUser(page)
    const received = (await (await api.get("/me/reviews/received?as=TENANT")).json()) as {
      items: unknown[]
    }
    expect(received.items).toHaveLength(0)
    await expect(page.getByText(comment)).toHaveCount(0)
  }

  await test.step("the tenant sees nothing of it, before and after Yes, I rented it", async () => {
    await signInAsTenant(page, key)
    await page.goto(`/tenancies/${id}`)
    await expect(page.getByTestId("is-this-you")).toBeVisible()
    await noneForTenant()
    await page.getByRole("button", { name: "Yes, I rented it" }).click()
    await expect(page.getByTestId("is-this-you")).toHaveCount(0)
    await noneForTenant()
    await shot(page, testInfo, "02-tenant-confirmed")
  })

  await test.step("the tenant reviews the owner: both publish", async () => {
    const api = await asPageUser(page)
    const reviewed = await api.post(`/tenancies/${id}/review-form`, {
      landlord: { ratingOverall: 4, body: "Answered quickly and returned the deposit on time." },
    })
    expect(reviewed.ok(), `tenant review: HTTP ${reviewed.status()}`).toBe(true)
    const tenantSide = (await reviewed.json()) as { landlord?: { status: string } }
    expect(tenantSide.landlord?.status).toBe("PUBLISHED")
    await noneForTenant()
    await signInAsOwner(page, `/tenancies/${id}`)
    const owner = await asPageUser(page)
    const written = (await (await owner.get("/me/reviews/written?as=LANDLORD&size=50")).json()) as {
      items: Array<{ body: string | null; status: string }>
    }
    expect(written.items.find((r) => r.body === comment)?.status).toBe("PUBLISHED")
  })
})
