// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest"
import { QueryClient, QueryClientProvider } from "@tanstack/react-query"
import { cleanup, configure, render, screen } from "@testing-library/react"
import userEvent from "@testing-library/user-event"
import { createMemoryRouter, RouterProvider } from "react-router-dom"
import { ApiError } from "@/api/errors"
import type { CurrentUser, TenancyInput } from "@/types/api"
import { detail, page } from "@/test/properties"
import { makeUser } from "@/test/users"
import TenancyRequestPage from "./TenancyRequestPage"

const api = vi.hoisted(() => ({
  user: null as unknown as CurrentUser,
  sent: [] as TenancyInput[],
  confirmed: [] as string[],
  refuse: null as null | (() => never),
}))

vi.mock("@/features/auth/authContext", async (importOriginal) => ({
  ...(await importOriginal<typeof import("@/features/auth/authContext")>()),
  useAuth: () => ({ state: { status: "signedIn", user: api.user } }),
}))
vi.mock("@/api/properties", async (importOriginal) => ({
  ...(await importOriginal<typeof import("@/api/properties")>()),
  fetchMyProperties: vi.fn(async () =>
    page([detail({ id: "home-1", buildingName: "Owner Court", status: "PUBLISHED" })]),
  ),
}))
vi.mock("@/api/tenancies", async (importOriginal) => ({
  ...(await importOriginal<typeof import("@/api/tenancies")>()),
  createTenancy: vi.fn(async (body: TenancyInput) => {
    api.sent.push(body)
    if (api.refuse) api.refuse()
    return { id: "t-new" }
  }),
  confirmTenancy: vi.fn(async (id: string) => {
    api.confirmed.push(id)
    return { id }
  }),
}))

function renderAt(path: string) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const router = createMemoryRouter(
    [
      { path: "/tenancies/new", element: <TenancyRequestPage /> },
      { path: "/tenancies/:id", element: <p>Tenancy page</p> },
    ],
    { initialEntries: [path] },
  )
  render(
    <QueryClientProvider client={client}>
      <RouterProvider router={router} />
    </QueryClientProvider>,
  )
  return router
}

beforeEach(() => {
  configure({ asyncUtilTimeout: 3000 })
  window.sessionStorage.clear()
  api.user = makeUser({ roles: ["LANDLORD"] })
  api.sent = []
  api.confirmed = []
  api.refuse = null
})
afterEach(cleanup)

describe("Add a tenant (landlord-adds-tenant S3)", () => {
  it("sends the home alone when nothing else is filled in", async () => {
    const router = renderAt("/tenancies/new")
    expect(await screen.findByRole("heading", { name: "Add a tenant" })).toBeTruthy()
    expect(screen.getByTestId("tenant-contact-privacy").textContent).toMatch(
      /never shown to anyone/,
    )
    await userEvent.click(screen.getByRole("button", { name: "Add tenant" }))
    await vi.waitFor(() => expect(router.state.location.pathname).toBe("/tenancies/t-new"))
    expect(api.sent).toEqual([{ propertyId: "home-1", livesThere: true }])
  })

  it("sends the name, contact, dates and rent it was given, and an undated stay they left", async () => {
    renderAt("/tenancies/new")
    await screen.findByRole("heading", { name: "Add a tenant" })
    await userEvent.type(screen.getByLabelText(/Tenant's name/), "Priya S.")
    await userEvent.type(screen.getByLabelText(/Tenant email/), "priya@example.com")
    await userEvent.type(screen.getByLabelText(/Tenant mobile number/), "98765 43210")
    await userEvent.type(screen.getByLabelText(/Monthly rent/), "25000")
    await userEvent.click(screen.getByTestId("tr-lives-there"))
    await userEvent.click(screen.getByRole("button", { name: "Add tenant" }))
    await vi.waitFor(() => expect(api.sent).toHaveLength(1))
    expect(api.sent[0]).toEqual({
      propertyId: "home-1",
      counterpartyName: "Priya S.",
      counterpartyEmail: "priya@example.com",
      counterpartyPhone: "98765 43210",
      livesThere: false,
      initialRentInr: 25000,
    })
  })

  it("offers to confirm the tenant's own record on 409 tenancy_exists", async () => {
    api.refuse = () => {
      throw new ApiError({
        status: 409,
        code: "tenancy_exists",
        detail: "This tenant already recorded their stay at this home.",
        conflict: { tenancyId: "t-theirs", from: "2024-03", status: "ACTIVE" },
      })
    }
    const router = renderAt("/tenancies/new")
    await screen.findByRole("heading", { name: "Add a tenant" })
    await userEvent.type(screen.getByLabelText(/Tenant email/), "asha@example.com")
    await userEvent.click(screen.getByRole("button", { name: "Add tenant" }))
    const card = await screen.findByTestId("tenancy-exists")
    expect(card.textContent).toMatch(/already recorded this stay/)
    await userEvent.click(screen.getByRole("button", { name: "Yes, confirm their stay" }))
    await vi.waitFor(() => expect(router.state.location.pathname).toBe("/tenancies/t-theirs"))
    expect(api.confirmed).toEqual(["t-theirs"])
  })
})
