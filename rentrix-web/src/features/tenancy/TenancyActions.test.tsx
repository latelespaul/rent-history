// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from "vitest"
import { QueryClient, QueryClientProvider } from "@tanstack/react-query"
import { cleanup, render, screen } from "@testing-library/react"
import userEvent from "@testing-library/user-event"
import type { Tenancy } from "@/types/api"
import { TenancyActions } from "./TenancyActions"

const api = vi.hoisted(() => ({ calls: [] as string[], sessions: [] as string[] }))

vi.mock("@/features/auth/authContext", async (importOriginal) => ({
  ...(await importOriginal<typeof import("@/features/auth/authContext")>()),
  useAuth: () => ({
    acceptSession: async ({ accessToken }: { accessToken: string }) => {
      api.sessions.push(accessToken)
    },
  }),
}))
vi.mock("@/api/tenancies", async (importOriginal) => ({
  ...(await importOriginal<typeof import("@/api/tenancies")>()),
  confirmTenancy: vi.fn(async (id: string) => {
    api.calls.push(`confirm ${id}`)
    return { id, accessToken: "fresh-token" }
  }),
  notMeTenancy: vi.fn(async (id: string) => {
    api.calls.push(`not-me ${id}`)
    return { id }
  }),
}))

/** A stay an owner added that silently linked the signed-in tenant (LT-3). */
const linked = {
  id: "t1",
  myRole: "TENANT",
  tenantLabel: "Priya S.",
  startDate: null,
  endDate: null,
  status: "ACTIVE",
  actions: {
    confirm: true,
    decline: false,
    cancel: false,
    end: true,
    addRentRecord: false,
    notMe: true,
  },
} as unknown as Tenancy

function renderActions(tenancy: Tenancy) {
  const client = new QueryClient()
  render(
    <QueryClientProvider client={client}>
      <TenancyActions tenancy={tenancy} />
    </QueryClientProvider>,
  )
}

afterEach(() => {
  cleanup()
  api.calls = []
  api.sessions = []
})

describe("Is this you? (LT-4)", () => {
  it("asks the linked tenant, names the owner's label, and Yes takes the new session", async () => {
    renderActions(linked)
    const box = screen.getByTestId("is-this-you")
    expect(box.textContent).toMatch(/Is this you\?/)
    expect(box.textContent).toMatch(/Priya S\./)
    // The plain "Confirm tenancy" button is not shown next to it.
    expect(screen.queryByRole("button", { name: "Confirm tenancy" })).toBeNull()
    await userEvent.click(screen.getByRole("button", { name: "Yes, I rented it" }))
    await vi.waitFor(() => expect(api.sessions).toEqual(["fresh-token"]))
    expect(api.calls).toEqual(["confirm t1"])
  })

  it("Not me unlinks", async () => {
    renderActions(linked)
    await userEvent.click(screen.getByRole("button", { name: "Not me" }))
    await vi.waitFor(() => expect(api.calls).toEqual(["not-me t1"]))
  })
})
