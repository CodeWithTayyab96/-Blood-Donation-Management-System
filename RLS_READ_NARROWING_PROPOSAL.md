# RLS read narrowing for `donors` and `requests` — proposal only

**Status:** proposal, 2026-12-22. Nothing in this document has been applied: no
policy, column grant, helper function or migration was changed or added.

**City scoping is rejected.** Donors must stay findable from any city: any-city
donor search, nearest-city-first ordering, and requests that a donor outside
the requester's city can still serve all depend on it. Do not filter reads by
city.

## What matching actually needs

| Table | Matching fields (any signed-in user) | Manager or owner only |
|---|---|---|
| `donors` | `id`, `name`, `blood_group`, `city`, `available_to_donate`, `last_donation_date` | `age`, `gender`, `weight`, `auth_id` |
| `requests` | `id`, `hospital`, `blood_group`, `units_needed`, `urgency`, `status`, `city`, `needed_by`, `requester_id` | `patient_name` |

`donors.phone` and `requests.contact` are already protected by column
privileges plus the `donor_phone()` / `request_contact()` SECURITY DEFINER
RPCs; that protection stays exactly as it is.

Notes:
- `requests.created_at` is not in the matching list but the request detail
  screen shows it. It is a non-sensitive timestamp: keep it readable, or
  include it in the restricted view. Do not drop it silently.
- Compatibility/eligibility currently uses `age` (18–65), `weight` (≥ 50 kg)
  and `last_donation_date` (90 days) on the phone
  (`BloodCompatibility.eligibility`). If `age` and `weight` become manager or
  owner only, non-managers cannot compute eligibility for other donors unless a
  helper or view exposes a computed `eligible` boolean (calculated server-side
  from the hidden columns).
- `RequestAdapter` currently shows `patient_name` on every row of the request
  browse list. If `patient_name` becomes owner/manager only, non-owners must
  stop seeing it there (design/product decision, app change required).

## Option A — column grants + SECURITY DEFINER helpers (recommended)

This matches the existing `donors.phone` / `requests.contact` pattern.

1. `revoke select on public.donors, public.requests from authenticated;`
   then `grant select (...)` with only the matching columns above.
2. Add SECURITY DEFINER helpers (`set search_path = public`,
   `revoke all ... from public`, `grant execute ... to authenticated`) for the
   hidden fields, each allowed only for `public.is_manager()` or the owner
   (`d.auth_id = auth.uid()` for donors, `r.requester_id = auth.uid()` for
   requests). This is required because `authenticated` is one database role
   for both managers and donors, so column privileges cannot differ by role —
   the manager/owner check has to live inside a helper, like `donor_phone()`.
   - e.g. `donor_private(p_donor_id bigint)` returning age/gender/weight for
     the owner or a manager, NULL otherwise;
   - e.g. `request_patient_name(p_request_id bigint)` for the requester or a
     manager;
   - optionally `donor_eligible(p_donor_id bigint)` returning boolean so
     non-managers get the eligibility answer without the raw age/weight.
3. Row-level policies (`donors read`, `requests read`) can stay
   `using (true)` for matching rows; the column grants are what hide the
   fields. Keep `donations read` as it is.

## Option B — restricted view(s)

- Views `donor_directory` and `request_board` exposing only the matching
  columns (plus a computed `eligible` flag for donors), owned by the table
  owner with a pinned `search_path`, `grant select` to `authenticated`, and the
  sensitive base-table columns revoked as in Option A.
- Because a view owned by the table owner does not apply the base tables' RLS,
  any row filter must be written into the view itself; the Supabase linter
  also flags "security definer view", so the reason must be documented.
- Pros: one clean PostgREST endpoint per directory and a natural place for the
  computed `eligible` flag. Cons: more client and API change
  (`/rest/v1/donor_directory`, `/rest/v1/request_board`) and a new class of
  object to verify.

Either option can be combined with computed eligibility. Option A is the
smaller change because it extends the pattern already used for phone numbers.

## Policy subqueries that read the hidden `auth_id`

Revoking `auth_id` from the `authenticated` SELECT grant affects policies whose
subqueries read `donors.auth_id`:

- `offers insert` currently checks:
  `exists (select 1 from donors where auth_id = auth.uid() and available_to_donate = true)`.
  Replace that subquery with a parameterless SECURITY DEFINER helper, e.g.
  `public.can_offer_as_current_donor()` returning boolean:
  `select exists (select 1 from public.donors d where d.auth_id = auth.uid() and d.available_to_donate = true)`.
  Policy becomes
  `donor_auth_id = auth.uid() and public.can_offer_as_current_donor()`.
  The helper takes no arguments and returns only a boolean, so it leaks
  nothing.
- `contact_details read own manager or accepted party` joins `donors d` on
  `d.auth_id = contact_details.user_id`. It must move behind a SECURITY
  DEFINER helper too (for example `public.donor_auth_id(p_donor_id bigint)` or
  a single `is_accepted_contact_party(...)` helper), otherwise accepted-party
  contact reads break once `auth_id` is revoked.
- `donors update own` uses `auth_id = auth.uid()` on its own row. Test it under
  the narrowed grant; if PostgreSQL requires the column privilege for the
  policy expression, move the check into a helper as well.
- `donor_phone()`, `request_contact()` and `complete_peer_donation()` are
  already SECURITY DEFINER and are unaffected.

## What would be required later (separate approved task)

1. **Migration** `sql/applied/supabase_read_narrowing.sql`: revoke/grant
   columns; create the helpers (`security definer`, `set search_path = public`,
   revoke from `public`, grant execute to `authenticated`); drop and recreate
   the affected policies (`offers insert`, `contact_details read ...`,
   `donors update own` if needed) so the file is re-runnable. Do not edit
   already-applied migration files.
2. **Rollback** `sql/applied/supabase_read_narrowing_rollback.sql`: restore the
   previous column grants, restore the previous policy definitions, drop the
   new helpers.
3. **`supabase_verify_policies.sql`**: add negative column-privilege checks
   (`authenticated` must NOT be able to select `donors.age/gender/weight/auth_id`
   or `requests.patient_name`), keep/extend the `readable_problems` list for
   the matching columns, update the expected policy list if policy names
   change, and check the new helper grants.
4. **SQL security assertions** in `supabase/ci/tests.sql`: a donor can read
   the matching donor/request columns; selecting a hidden column fails with
   42501; owner/manager helpers return the hidden fields only to the owner or
   manager; an available donor can still insert an offer (helper path) and an
   unavailable donor cannot; accepted-party contact reads and unrelated-user
   denials still hold; donor self-update and manager update still work.
5. **`sql.yml`**: add both new files to forward pass 1, the rollback pass and
   forward pass 2, so the existing replay + rollback + re-apply + security
   tests cover them.
6. **App changes shipped first:** make the `SupabaseClient` donor/request
   column lists role-dependent or helper-based, stop showing `patient_name` to
   non-owners/non-managers in the request list, provide eligibility from a
   helper/view, and adjust the `SupabaseSync.pullDonors` / `pullRequests`
   keep-rules that currently key on `authId` and `requesterId`.
7. **Compatibility:** installed APKs up to 1.29 select the sensitive columns
   directly. Applying the narrowing before those phones update makes donor and
   request queries fail with 42501, so the migration must be timed with a new
   app release.

No migration is written or applied by this proposal, and no live Supabase
policy, grant or data is changed.
