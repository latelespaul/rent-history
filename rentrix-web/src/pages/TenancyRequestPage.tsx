import { useState, type FormEvent, type ReactNode } from "react"
import { useMutation } from "@tanstack/react-query"
import { Link, useNavigate, useSearchParams } from "react-router-dom"
import { confirmTenancy, createTenancy } from "@/api/tenancies"
import { isApiError } from "@/api/errors"
import { Container } from "@/components/layout/Container"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Label } from "@/components/ui/label"
import { Notice } from "@/components/ui/notice"
import { EmptyState } from "@/components/ui/states"
import { useAuth } from "@/features/auth/authContext"
import { monthLabel, placeLine, propertyTitle } from "@/features/property/labels"
import { useProperty } from "@/features/property/useProperties"
import { ActionError } from "@/features/tenancy/ApprovalPrompt"
import { PickHome } from "@/features/tenancy/PickHome"
import { today, wholeNumber } from "@/features/tenancy/labels"
import {
  checkTenancyForm,
  friendlyFieldError,
  type TenancyField,
  type TenancyFieldErrors,
} from "@/features/tenancy/tenancyForm"
import { useMyProperties, useRefreshTenancyData } from "@/features/tenancy/useTenancies"
import { useSessionDraft } from "@/lib/draft"
import type { PropertyDetail, TenancyInput } from "@/types/api"

const selectClass = "h-10 w-full rounded-md border border-line-strong bg-surface px-3 text-sm"
const optional = <span className="font-normal text-ink-500">(optional)</span>

function newKey(): string {
  return typeof crypto !== "undefined" && "randomUUID" in crypto
    ? crypto.randomUUID()
    : `${Date.now()}-${Math.random().toString(36).slice(2)}`
}

function Field({
  id,
  label,
  hint,
  error,
  children,
}: {
  id: string
  label: ReactNode
  hint?: string
  error?: string
  children: ReactNode
}) {
  return (
    <div className="space-y-1.5">
      <Label htmlFor={id}>{label}</Label>
      {children}
      {error ? (
        <p className="text-xs text-danger-600">{error}</p>
      ) : (
        hint && <p className="text-xs text-ink-500">{hint}</p>
      )}
    </div>
  )
}

/**
 * 409 `tenancy_exists` (LT-8): the contact the owner typed belongs to a tenant who already recorded
 * their stay at this home. The owner confirms that stay instead of adding it twice.
 */
function TenancyExists({ error }: { error: unknown }) {
  const navigate = useNavigate()
  const refresh = useRefreshTenancyData()
  const conflict = isApiError(error) ? error.problem.conflict : undefined
  const confirm = useMutation({
    mutationFn: (id: string) => confirmTenancy(id),
    onSuccess: async (tenancy) => {
      await refresh()
      navigate(`/tenancies/${tenancy.id}`)
    },
  })
  if (!conflict?.tenancyId) return null
  const id = conflict.tenancyId
  const period = conflict.from
    ? ` (${monthLabel(conflict.from)} – ${monthLabel(conflict.to) ?? "now"})`
    : ""
  return (
    <Notice tone="warn" icon="tenancy" data-testid="tenancy-exists">
      <p className="font-semibold">Your tenant already recorded this stay</p>
      <p className="mt-1">
        A tenant with this email or phone added their stay at this home{period}. Confirm it instead
        of adding it again.
      </p>
      <div className="mt-2 flex flex-wrap gap-2">
        <Button size="sm" disabled={confirm.isPending} onClick={() => confirm.mutate(id)}>
          Yes, confirm their stay
        </Button>
        <Button asChild size="sm" variant="outline">
          <Link to={`/tenancies/${id}`}>Open it</Link>
        </Button>
      </div>
      {confirm.isError && <ActionError error={confirm.error} />}
    </Notice>
  )
}

/**
 * Record a tenancy (`/tenancies/new`, DESIGN.md "record-a-tenancy form"). An owner adds a tenant
 * on one of their listed homes with every field optional (landlord-adds-tenant S3): the stay
 * stands at once, and the private email or phone only links the tenant's account, silently. A
 * tenant picks the home first ("Which home did you rent?", or `?property=` from a property page)
 * and the landlord confirms within 14 days. `?as=tenant` (My tenancies in Tenant mode) records as
 * the tenant even for a landlord. Both sides then see it in `/me/tenancies`. What the user typed
 * is kept in the tab (`useSessionDraft`), so a detour does not lose it.
 */
export default function TenancyRequestPage() {
  const [params] = useSearchParams()
  const navigate = useNavigate()
  const { state } = useAuth()
  const roles = state.user?.roles ?? []
  const isLandlord = roles.includes("LANDLORD")
  const mine = useMyProperties()
  const propertyParam = params.get("property") ?? ""
  const asTenant = params.get("as") === "tenant"
  const listed = (mine.data?.items ?? []).filter(
    (p) => p.status === "PUBLISHED" || p.status === "ARCHIVED",
  )
  const ownsParam = listed.some((p) => p.id === propertyParam)
  const asLandlord =
    isLandlord && !asTenant && (!propertyParam || ownsParam || !roles.includes("TENANT"))
  const target = useProperty(asLandlord ? "" : propertyParam)

  const [draft, setDraft, clearDraft] = useSessionDraft(`tenancy:${propertyParam}`, {
    propertyId: propertyParam,
    name: "",
    email: "",
    phone: "",
    startDate: "",
    endDate: "",
    livesThere: "yes",
    rent: "",
    deposit: "",
  })
  const { propertyId, name, email, phone, startDate, endDate, rent, deposit } = draft
  const livesThere = draft.livesThere !== "no"
  const field = (name: keyof typeof draft) => (value: string) =>
    setDraft((current) => ({ ...current, [name]: value }))
  const setPropertyId = field("propertyId")
  const setName = field("name")
  const setEmail = field("email")
  const setPhone = field("phone")
  const setStartDate = field("startDate")
  const setEndDate = field("endDate")
  const setRent = field("rent")
  const setDeposit = field("deposit")
  const [checked, setChecked] = useState<TenancyFieldErrors>({})
  const [idempotencyKey] = useState(newKey)
  const refresh = useRefreshTenancyData()

  const create = useMutation({
    mutationFn: (body: TenancyInput) => createTenancy(body, idempotencyKey),
    onSuccess: async (tenancy) => {
      clearDraft()
      await refresh()
      navigate(`/tenancies/${tenancy.id}`)
    },
  })
  const apiFieldErrors = isApiError(create.error) ? create.error.fieldErrors : []
  const fieldError = (field: TenancyField) => {
    const fromApi = apiFieldErrors.find((e) => e.field === field)
    return checked[field] ?? (fromApi ? friendlyFieldError(fromApi) : undefined)
  }
  // Field errors show under their fields; the notice then only points at them.
  const shownInline = apiFieldErrors.length > 0

  const chosen = asLandlord ? propertyId || listed[0]?.id || "" : propertyParam

  const onSubmit = (event: FormEvent) => {
    event.preventDefault()
    const errors = checkTenancyForm({
      asLandlord,
      email,
      phone,
      startDate,
      endDate: asLandlord && livesThere ? "" : endDate,
      livesThere,
      rent,
      deposit,
    })
    setChecked(errors)
    if (Object.keys(errors).length > 0) {
      create.reset()
      return
    }
    const depositInr = wholeNumber(deposit)
    const initialRentInr = wholeNumber(rent)
    const ended = asLandlord ? !livesThere : Boolean(endDate)
    create.mutate({
      propertyId: chosen,
      ...(asLandlord && name.trim() ? { counterpartyName: name.trim() } : {}),
      ...(asLandlord && email.trim() ? { counterpartyEmail: email.trim() } : {}),
      ...(asLandlord && phone.trim() ? { counterpartyPhone: phone.trim() } : {}),
      ...(asLandlord ? { livesThere } : {}),
      ...(startDate ? { startDate } : {}),
      ...(ended && endDate ? { endDate } : {}),
      ...(initialRentInr !== undefined ? { initialRentInr } : {}),
      ...(depositInr !== undefined ? { depositInr } : {}),
    })
  }

  if (!asLandlord && !propertyParam) {
    return (
      <main>
        <Container className="max-w-[720px] py-8">
          <PickHome
            to={(id) =>
              `/tenancies/new?property=${encodeURIComponent(id)}${asTenant ? "&as=tenant" : ""}`
            }
          />
        </Container>
      </main>
    )
  }

  if (asLandlord && mine.isSuccess && listed.length === 0) {
    return (
      <main>
        <Container className="py-12">
          <EmptyState
            icon="home"
            title="No listed property yet"
            description="A tenant can be added once a property is published. Add one and submit it for review."
            action={
              <Button asChild>
                <Link to="/me/properties/new">Add property</Link>
              </Button>
            }
          />
        </Container>
      </main>
    )
  }

  const home: PropertyDetail | undefined = asLandlord
    ? listed.find((p) => p.id === chosen)
    : target.data

  return (
    <main>
      <Container className="max-w-[720px] space-y-6 py-8">
        <div>
          <h1 className="font-display text-3xl font-semibold text-ink-900">
            {asLandlord ? "Add a tenant" : "Record your tenancy"}
          </h1>
          <p className="mt-1 text-ink-500">
            {asLandlord
              ? "Every field is optional. The stay is saved at once and shows “Not verified yet” until our team checks it."
              : "The landlord confirms within 14 days, or the request expires. It shows “Not verified yet” until our team checks it."}
          </p>
        </div>

        <form
          noValidate
          onSubmit={onSubmit}
          aria-label="Tenancy request"
          className="space-y-4 rounded-xl border border-line bg-surface p-6 shadow-sm"
        >
          {asLandlord ? (
            <Field
              id="tr-property"
              label="Property"
              error={fieldError("propertyId")}
              hint="Published or archived homes only."
            >
              <select
                id="tr-property"
                className={selectClass}
                value={chosen}
                onChange={(e) => setPropertyId(e.target.value)}
              >
                {listed.map((p) => (
                  <option key={p.id} value={p.id}>
                    {propertyTitle(p)}
                    {p.unitLabel ? ` · ${p.unitLabel}` : ""} · {p.locality}
                  </option>
                ))}
              </select>
            </Field>
          ) : (
            <div className="rounded-lg border border-line bg-sunk/40 p-4">
              <p className="text-xs text-ink-500">Home</p>
              <p className="font-semibold text-ink-900">
                {home ? propertyTitle(home) : target.isError ? "Home not found" : "Loading…"}
              </p>
              {home && <p className="text-sm text-ink-500">{placeLine(home)}</p>}
            </div>
          )}

          {asLandlord && (
            <fieldset className="space-y-4" aria-label="Your tenant">
              <Field
                id="tr-name"
                label={<>Tenant&apos;s name {optional}</>}
                hint="Only you see it."
              >
                <Input
                  id="tr-name"
                  autoComplete="off"
                  maxLength={80}
                  value={name}
                  onChange={(e) => setName(e.target.value)}
                  className="h-10"
                />
              </Field>
              <Field
                id="tr-email"
                label={<>Tenant email {optional}</>}
                error={fieldError("counterpartyEmail")}
              >
                <Input
                  id="tr-email"
                  type="email"
                  aria-invalid={fieldError("counterpartyEmail") ? true : undefined}
                  autoComplete="off"
                  value={email}
                  placeholder="name@example.com"
                  onChange={(e) => setEmail(e.target.value)}
                  className="h-10"
                />
              </Field>
              <Field
                id="tr-phone"
                label={<>Tenant mobile number {optional}</>}
                error={fieldError("counterpartyPhone")}
              >
                <Input
                  id="tr-phone"
                  type="tel"
                  inputMode="tel"
                  aria-invalid={fieldError("counterpartyPhone") ? true : undefined}
                  autoComplete="off"
                  value={phone}
                  placeholder="98765 43210"
                  onChange={(e) => setPhone(e.target.value)}
                  className="h-10"
                />
              </Field>
              <Notice tone="info" icon="lock" data-testid="tenant-contact-privacy">
                The email and phone are never shown to anyone. We use them only to link this stay to
                your tenant&apos;s account if they have one, and you are not told whether they do.
                You see them masked.
              </Notice>
            </fieldset>
          )}

          <div className="grid gap-4 sm:grid-cols-2">
            <Field
              id="tr-start"
              label={asLandlord ? <>Moved in {optional}</> : "Start date"}
              error={fieldError("startDate")}
            >
              <Input
                id="tr-start"
                type="date"
                aria-required={asLandlord ? undefined : "true"}
                aria-invalid={fieldError("startDate") ? true : undefined}
                max={today()}
                value={startDate}
                onChange={(e) => setStartDate(e.target.value)}
                className="h-10"
              />
            </Field>
            {asLandlord && (
              <label className="flex items-center gap-2 self-end pb-2 text-sm text-ink-900">
                <input
                  type="checkbox"
                  data-testid="tr-lives-there"
                  checked={livesThere}
                  onChange={(e) => field("livesThere")(e.target.checked ? "yes" : "no")}
                  className="size-4 accent-teal-600"
                />
                They still live here
              </label>
            )}
            {(!asLandlord || !livesThere) && (
              <Field
                id="tr-end"
                label={
                  asLandlord ? (
                    <>
                      Moved out{" "}
                      <span className="font-normal text-ink-500">
                        {startDate ? "" : "(optional without a move-in date)"}
                      </span>
                    </>
                  ) : (
                    <>
                      End date <span className="font-normal text-ink-500">(only if it ended)</span>
                    </>
                  )
                }
                error={fieldError("endDate")}
              >
                <Input
                  id="tr-end"
                  type="date"
                  max={today()}
                  min={startDate || undefined}
                  value={endDate}
                  onChange={(e) => setEndDate(e.target.value)}
                  className="h-10"
                />
              </Field>
            )}
            <Field
              id="tr-rent"
              label={asLandlord ? <>Monthly rent (₹) {optional}</> : "Monthly rent (₹)"}
              error={fieldError("initialRentInr")}
            >
              <Input
                id="tr-rent"
                inputMode="numeric"
                aria-required={asLandlord ? undefined : "true"}
                aria-invalid={fieldError("initialRentInr") ? true : undefined}
                value={rent}
                onChange={(e) => setRent(e.target.value)}
                className="h-10"
              />
            </Field>
            <Field
              id="tr-deposit"
              label={
                <>
                  Deposit (₹) <span className="font-normal text-ink-500">(optional)</span>
                </>
              }
              error={fieldError("depositInr")}
            >
              <Input
                id="tr-deposit"
                inputMode="numeric"
                value={deposit}
                onChange={(e) => setDeposit(e.target.value)}
                className="h-10"
              />
            </Field>
          </div>

          <Notice tone="info" icon="lock">
            Dates, deposit and the flat number stay private to the two of you. Only the monthly
            rent, by month, joins the home&apos;s rent history.
          </Notice>
          <Notice tone="info" icon="document">
            Rental agreement upload (private proof) comes with document uploads.
          </Notice>

          {create.isError &&
            (shownInline ? (
              <Notice tone="danger">Some details need a fix: see the messages above.</Notice>
            ) : isApiError(create.error) && create.error.code === "tenancy_exists" ? (
              <TenancyExists error={create.error} />
            ) : (
              <ActionError error={create.error} startDate={startDate || undefined} />
            ))}
          <div className="flex flex-wrap gap-2">
            <Button type="submit" disabled={create.isPending || !chosen}>
              {create.isPending ? "Saving…" : asLandlord ? "Add tenant" : "Send to landlord"}
            </Button>
            <Button type="button" variant="ghost" onClick={() => navigate(-1)}>
              Cancel
            </Button>
          </div>
        </form>
      </Container>
    </main>
  )
}
