# Deegee architecture

As of 22 November 2026.

Deegee is one Expo codebase serving phone, desktop and the public website, talking to a Spring
Boot API over Postgres. Every shilling moves through a double-entry ledger, which is the one
design decision the rest of the system is arranged around.

```
            ┌──────────────── One Expo codebase, TypeScript ────────────────┐
            │   Phone app                        Website and PWA            │
            │   iOS and Android, built with EAS  static export, CF Pages    │
            └───────────────────────────────┬──────────────────────────────-┘
                                            │ HTTPS, JWT access + refresh
            ┌───────────────────────────────▼──────────────────────────────┐
            │  Deegee API — Spring Boot 4.1 on Java 21, hosted on Render   │
            │  auth · catalog · wallet (ledger) · studio · payouts ·       │
            │  admin · audio · media                                       │
            │  The server owns money; the app only displays what it returns│
            └──────┬─────────────────────┬──────────────────────┬──────────┘
                   │                     │                      │
          ┌────────▼───────┐  ┌──────────▼───────┐  ┌───────────▼─────────┐
          │ Neon Postgres  │  │  Cloudflare R2   │  │   Mobile money      │
          │ catalogue,     │  │  audio, artwork  │  │   MTN and Airtel    │
          │ users, ledger  │  │  written, not on │  │   simulated, no     │
          │ Ohio (→ EU)    │  │                  │  │   aggregator yet    │
          └────────────────┘  └──────────────────┘  └─────────────────────┘
```

The phone app and the website are the same code, so a screen built once appears on all three.
Nothing but the API touches the database, and nothing but the ledger moves money.

## Where it runs

Four managed services, no servers to patch and nothing on AWS. Each does one job, and each can be
swapped without touching the other three.

| Piece | What it is | Job in Deegee | Cost now |
| --- | --- | --- | --- |
| Cloudflare Pages | Static file host with a global CDN | Serves the website and PWA | Free |
| Render | Runs a container from the repo | Runs the Spring Boot API | Free tier, sleeps when idle |
| Neon | Managed Postgres that scales to zero | The whole database | Free tier |
| Cloudflare R2 | Object storage, no charge to read out | Audio and artwork | Not switched on |

Under 5,000 users this stays in the region of 25 to 50 USD a month. The first real bill is Render,
once the API can no longer be allowed to sleep.

The CDN matters more than it looks. Uganda is far from every one of these regions, so the website
is fast only because Cloudflare keeps a copy near Kampala. The API has no such copy, which is why
its region is worth getting right.

Both halves run in Frankfurt, moved there on 22 November 2026. Ohio was roughly 11,900 km from
Kampala; Frankfurt is about 5,900 km and is the only European option either platform offers.
Uganda is landlocked, so its traffic runs overland to Mombasa and then north through the Red Sea
cables to Europe — Frankfurt is where that path already goes. Nairobi would be better; nobody
offers it.

Neither platform can move a running service: Render fixes a region at service creation and Neon at
project creation, so the move meant building both halves again and cutting over. The runbook is in
DEPLOY.md, and it is worth keeping: the same work is needed for any future region change, and it
gets dearer the more real money sits in the ledger.

## How money moves

No balance is ever edited. Every movement is a transaction whose lines sum to zero, written by one
class, `Ledger.post`, which throws if they do not. A bug can therefore lose a sale, but it cannot
create or destroy a shilling, and any balance can be rebuilt from the entries.

Money is whole Ugandan shillings as integers. There are no floats anywhere in the money path.

Seven account kinds hold it:

| Account | Whose money | One per |
| --- | --- | --- |
| `USER_WALLET` | A fan's | User |
| `ARTIST_EARNINGS` | An artist's, until withdrawn | Artist |
| `PAYOUTS_IN_FLIGHT` | An artist's, mid-withdrawal | System |
| `UPRS_PAYABLE` | The society's | System |
| `SONGWRITERS_PAYABLE` | Writers in no society | System |
| `PLATFORM_REVENUE` | Deegee's | System |
| `PROVIDER_CLEARING` | Cash at the mobile money provider | System |

Account ids are deterministic — a UUID v3 of `KIND:owner` — so seed data and code agree without a
lookup.

The split rules are placeholders until the UPRS licence and artist terms are signed, and they live
in two places that must agree: `MoneySplits.java` on the server and `src/lib/money.ts` in the app,
tested against the same cases in both. The server is the one that actually moves money.

- **A sale.** 10% is the song share, divided per songwriter: society members through UPRS, others
  paid directly. Of what is left, Deegee keeps 20% and the artist takes the rest. Rounding
  remainders go to the artist.
- **A gift.** The artist takes 95%, Deegee 5%. A gift is not a song sale, so no songwriter share.

Two consequences fall out of the design rather than being added to it. `PROVIDER_CLEARING` runs
negative, because a top-up moves money out of it into a wallet, so the cash Deegee holds is its
mirror image. And since every account is in the same system, the liabilities plus Deegee's revenue
must equal that cash — the admin screen subtracts the two and shows the difference. Zero is the
only right answer.

## The API

One Spring Boot service, split into packages by what they are responsible for rather than by
layer. There are no `controllers`, `services` and `repositories` folders; `wallet` holds its own
controller, service, entities and repositories together, so a change to how money moves touches
one directory.

| Package | Holds |
| --- | --- |
| `auth` | Phone sign-in by one-time code, JWT access and refresh tokens, roles |
| `catalog` | Artists, releases, tracks, and what the public may see |
| `wallet` | The ledger, checkout, purchases, gifts, top-ups |
| `studio` | Artist mode: applications, profile edits, uploads, earnings, their own insights |
| `payouts` | Withdrawals to mobile money, and the hold before one is allowed |
| `admin` | The review queue, the decisions, and Deegee's own insights |
| `audio` | Loudness analysis, transcoding, the 30-second preview cut |
| `media` | Storing and serving audio and artwork |

Schema changes go through Flyway, eight migrations so far, never through Hibernate's auto-DDL.

The endpoints worth knowing:

| Endpoint | Does |
| --- | --- |
| `POST /v1/auth/otp`, `/verify`, `/refresh` | Sign in with a phone number and a code |
| `GET /v1/catalog` | The whole catalogue in one response, cached in the app |
| `POST /v1/checkout` | Buy a track or release, or send a gift, in one call |
| `POST /v1/webhooks/dpo` | Where DPO says a payment finished. Unsigned, so it is a nudge to go and ask, never the answer |
| `POST /v1/webhooks/dusupay` | The same for DusuPay, whose webhook is signed and can be believed |
| `POST /v1/webhooks/mock-mobile-money` | The same, for development, where no money moves |
| `GET /v1/tracks/{id}/play` | A signed link: the full song for owners, a preview for everyone |
| `PATCH /v1/artist/profile` | An approved artist editing their page, without going back to review |
| `GET /v1/artist/insights` | An artist's own numbers; takes no id, so it can only be theirs |
| `GET /v1/admin/insights` | Deegee's numbers across every artist; admins only |

Three rules hold across all of them:

- Every money call carries an `Idempotency-Key` created once per screen, so a retry cannot charge
  twice.
- An artist cannot buy from or gift to their own catalogue, which would move money in a circle and
  inflate their sales.
- Changing the payout number pauses withdrawals for 24 hours. It is where money leaves Deegee, so
  it is the first thing someone who has taken over an account changes; a day's wait costs that
  attack the speed it depends on and costs an artist who has changed SIM a day.
- Admin is a role granted at sign-in to the phone numbers in `DEEGEE_ADMIN_PHONES`, so adding or
  removing an admin takes effect the next time they sign in, with no deploy.

88 tests run against H2 in PostgreSQL mode, with the product's own Flyway migrations and the demo
catalogue switched on. They load the same script a demo does rather than keeping a private copy of
the rows, so the two cannot drift apart.

## The app

Expo Router: every file under `src/app` is a route, and the same files render on iOS, Android and
the web. Anything that is not a route lives outside that folder.

The layout is decided at runtime rather than in CSS, because React Native has no media queries.
`src/lib/breakpoints.ts` reads the window width and returns `phone`, `wide` (760 and up) or
`wider` (1100 and up), plus how many columns a grid should use. Above 760 the root layout swaps the
tab bar for a sidebar and docks the player along the bottom, which is why the desktop site looks
like Spotify rather than a stretched phone.

Artists sit at the top level of the routing table, so an artist's handle is their whole address:
`deegee.ug/apass`. The handle is a column on the artist, not worked out from their name, so a
rename never moves the page out from under a link someone has already shared. `src/app/[slug].tsx`
resolves it, `src/lib/slug.ts` holds the rule for judging a handle somebody is typing, and the old
`/artist/{id}` paths 301 to the new ones through a `_redirects` file written at build time.

State is split by how long it needs to live:

| Store | Holds | Kept in |
| --- | --- | --- |
| `session` | Tokens and the signed-in user | Keychain or Keystore; browser storage on web |
| `wallet` | Balance, purchases, what you own | Server, cached |
| `player` | Queue and what is playing | Memory |
| `offline`, `likes`, `settings` | Saved songs, likes, preferences | Device |

Four conventions carry most of the consistency:

- Screens stay thin and never call `fetch`; everything goes through `src/api`.
- Colours, fonts, spacing and radii come only from `src/lib/theme.ts`.
- Styles sit in a `StyleSheet.create` at the bottom of each file, with only runtime values inline.
- Pure logic gets a test beside it.

The look: near-black with warmth in it, so photographs of artists belong on it. Gold carries every
action and every price. Red appears only as a short rule under a heading, never as a fill or a
button.

## The website

The browser build is the one that can take mobile money directly. No store sits between a fan and
an artist, so there is no 30% cut and no billing rule to work around. That makes it the commercial
centre of the product rather than a marketing site, and the native apps the convenience.

Every page is written out as its own HTML file at build time, so a search engine or a WhatsApp
preview sees real content without running any JavaScript. `npm run build:web` runs four steps in
order: take a snapshot of the catalogue into the repo, export the site, write the SEO tags and
redirects, then list what the service worker should hold offline.

That ordering has a consequence worth remembering: **a new release has no page of its own until the
next build.** Publishing should trigger a rebuild.

Anyone can browse, open an artist or a release, and hear the 30-second previews without an account.
A phone number is only asked for at the point of paying. This is also what makes the site findable,
since a search result that demanded a login would rank as a login page.

What makes it an app rather than a page: a manifest, a service worker that caches the shell, bought
songs saved in the browser and played from there, lock-screen controls, and an install prompt. Each
of these has a do-nothing twin with a `.ts` extension that the native builds use instead.

Two things here have already bitten and are worth not repeating:

- The service worker must not call `skipWaiting()` on install. Activating over a live page deletes
  the cache the running build is still reading from, and the open app goes blank.
- The build hash is written into `sw.js`, because a browser only installs a new worker when that
  file's own bytes change. Without it, everyone keeps the build they first visited however many
  times you deploy.

iPhone is the open question. Safari has a long history of stopping a PWA's audio when the screen
locks. If it cannot hold a song through a lock, that is the argument for a listen-only native iOS
app, which Apple's reader rule allows because nothing is sold inside it.

## What changed

The decisions that moved the architecture, newest first. Cosmetic work is left out.

| Date | Change | Why it matters |
| --- | --- | --- |
| 23 Nov 2026 | DPO Pay added, and collections split from payouts | DPO collects but cannot pay out, so one provider setting became two |
| 23 Nov 2026 | DusuPay mobile money, behind the existing gateway interface | One integration reaches MTN and Airtel; the app and the ledger did not change, only what sits behind them |
| 23 Nov 2026 | Demo catalogue became a switch | `DEEGEE_DEMO_CATALOGUE=true` loads it into an empty database; off by default, so production ships empty |
| 22 Nov 2026 | Demo catalogue removed from the migrations | It used to reach every database, including production, as the first thing a real visitor saw |
| 22 Nov 2026 | Artists can edit their own profile, `PATCH /v1/artist/profile` | Closes the last thing only an admin could do; handles became a stored column, so a rename no longer moves a page |
| 22 Nov 2026 | Both halves moved from Ohio to Frankfurt | Roughly halves the distance to Kampala; needed rebuilding both services, since neither region can be changed |
| 22 Nov 2026 | Admin insights, `GET /v1/admin/insights` | Makes the float auditable: liabilities checked against cash in, and a gap shown |
| 22 Nov 2026 | Artist insights, `GET /v1/artist/insights` | Earnings read from the ledger, not counted from orders, so wallet-paid and directly-paid sales agree |
| 19 Nov 2026 | Artists moved to the top-level route | An artist's name becomes their address; old paths 301 |
| 19 Nov 2026 | Runtime breakpoints and a sidebar shell | One codebase now serves phone, tablet and desktop properly |
| 17 Nov 2026 | `skipWaiting()` removed from the service worker | A deploy no longer blanks an app someone has open |
| Earlier | Double-entry ledger replaced direct balance writes | Money became auditable and impossible to create by accident |
| Earlier | Checkout collapsed to one call and one PIN prompt | A fan pays once instead of topping up and then buying |

The two oldest entries are the ones the rest of the system now rests on. The ledger is what made
both insights screens possible at all, and the single-call checkout is what makes the website
viable without an app store.

Deegee ships empty. Until the first artist publishes, the home screen is an empty state that says
what Deegee is and offers an artist the way in — not a rare edge case but the only home screen
anybody sees at launch, so it is a designed page rather than a guard.

A demo catalogue — five invented artists, sixteen AI-generated songs — can be switched on with
`DEEGEE_DEMO_CATALOGUE=true`. It loads at startup, only into a database with no artists in it, and
brings its recordings with it. Off by default, and it should stay off anywhere a stranger can
reach: the point of removing it from the migrations was that nobody arriving at Deegee should be
shown music nobody made. The test suite switches it on, so the tests and the demo exercise the
same script.

## Known gaps

What is not built, not decided, or knowingly wrong. Roughly in the order they would hurt.

**Sign-in codes are built to send by SMS but nothing is switched on.** Until `DEEGEE_SMS_PROVIDER=africastalking`
is set, the only sender writes each code to the server log, so no real person can sign in: the code
exists only for someone reading Render's logs. The Africa's Talking sender is written and tested
against a stand-in server; no SMS has been sent through the real service. It needs an account, an API
key (`DEEGEE_AT_API_KEY`) and the application's username (`DEEGEE_AT_USERNAME`; `sandbox` sends
nothing to a real phone). A production sender ID (`DEEGEE_AT_SENDER_ID`) has to be registered with
them first, and an unapproved one is refused. Nobody has checked their Ugandan routes, whether they
treat these as promotional messages that a recipient can opt out of, or what a message costs. A failed
send tells the person the code did not go, and does not count against their five requests an hour.

**Notifications are built but send nothing yet.** The whole chain works — a sale fires an event, the
event becomes words, and the words go to every phone the artist has registered — but two things are
missing before anything reaches a handset. `deegee.notify.provider` is `log`, which writes each
notification to the Render log instead of sending it; set `DEEGEE_NOTIFY_PROVIDER=expo` to send.
And `app.json` has no `extra.eas.projectId`, which Expo needs to mint a push token: until
`eas init` has run, `registerThisPhone` logs a warning and returns null, so no phone is ever
registered. Push also needs a development or release build — Expo Go on Android has not carried
remote push since SDK 53 — and the web build has no push at all.

Expo's push service itself is free, with no per-message charge. The costs are the Apple Developer
Program membership and the Play Console fee, both of which shipping the app needs anyway.

**Artists with no smartphone hear nothing.** Push is the only channel. The event plumbing is
channel-agnostic — `PushSender` is an interface with two implementations already — so SMS can be
added as a second one, but it would mean a third provider account and a per-message cost.

**New-release notifications can't be sent.** Following an artist is stored on the device
(`src/store/likes.ts`, cleared on sign-out) and never reaches the server, so Deegee cannot tell who
follows whom and cannot notify them. The fan-facing switch for it has been taken out of Settings
rather than left there doing nothing. Making it real means moving follows to the server.

**Media is on Render's disk.** That disk is wiped on every deploy, so uploaded audio and artwork do
not survive one, and every byte a fan streams is billed as Render bandwidth. The R2 code is written
and not switched on; it needs a bucket, an API token, and `DEEGEE_R2_ACCOUNT_ID`, `DEEGEE_R2_BUCKET`,
`DEEGEE_R2_ACCESS_KEY` and `DEEGEE_R2_SECRET_KEY` set in Render. This blocks artist photo uploads as
well.

**Two providers, and neither has ever been spoken to.** DPO takes payments and DusuPay can also
pay artists out; `deegee.payments.provider` and `payout-provider` choose, separately, because DPO
publishes no payout API and Deegee needs both halves.

The two are handled in opposite directions, which is about the providers rather than the care
taken. DusuPay signs its webhook, so the webhook is checked and believed. DPO's callback carries no
signature at all — anyone could send one — so it is treated as a nudge: it names a transaction, and
Deegee then asks DPO over an authenticated connection what really happened. That answer moves the
money. A forged DPO callback achieves nothing but a wasted question.

**Swarmbyte is written but has never spoken to Swarmbyte.** It is the one provider that both
collects and pays out, so `DEEGEE_PAYMENTS_PROVIDER=swarmbyte` alone is enough. It is built against
their public API docs and tested against a stand-in server; no call has ever left for
`core.swarmbyte.com`. Its webhooks are unsigned, so they get the DPO treatment: a webhook only names
a transaction, and Deegee asks Swarmbyte what happened before anything moves. The status answer
carries the reference Deegee sent, which is how the right order or withdrawal is found, because the
webhook body carries none. `AMBIGUOUS` is left unsettled on purpose and logged loudly. The docs leave
these open, and each needs an answer from Swarmbyte before real money:

- *Who holds the wallet, and under which licence.* "Collect, hold and pay out" means someone is
  keeping fans' and artists' money.
- *Settlement and fees.* Collections credit the wallet net of a fee, and a payout debits the amount
  plus a fee, so the real wallet runs below `PROVIDER_CLEARING` by exactly the fees. The ledger does
  not model that yet; a fee account is the fix once the rates are known.
- *The IP allowlist.* Every call, including asking for a token, must come from an address on a list
  of at most three. Render's outbound addresses have to fit on it, or a static-IP proxy is needed.
- *KYC.* Their docs say an unverified merchant is refused, so this cannot be switched on before the
  business is registered.
- *No sandbox, retry policy or full status list is documented.* Nothing polls pending payments, so
  a webhook that never arrives (the free API may be asleep when it does) leaves a payment pending.
- *The payout wallet must be funded by hand.* An empty wallet surfaces as `PAYOUT_WALLET_EMPTY` on
  approving a withdrawal, and the withdrawal stays where it was until it is approved again.

**DusuPay is written but has never spoken to DusuPay.** The integration is built against their
published contract and tested against a stub; no call has ever left for `sandboxapi.dusupay.com`,
because this machine cannot reach it. Everything up to the first real sandbox call is done;
whether the first real call works is unknown.

Two specifics to settle with them before trusting it. Their documentation does not say how the
webhook HMAC is encoded and their own samples disagree — hex in PHP, Node and Python, Base64 in
Java, C# and Ruby — and they differ again on whether the signing key is used raw or Base64-decoded.
Deegee accepts all four and logs which one matched, so the first real webhook answers the question;
it can be narrowed afterwards. And their docs state the merchant-account prerequisite for the live
platform without saying whether sandbox keys need a merchant application first.

**No merchant account.** All three Ugandan aggregators require a registered business before live
keys. Sandbox work needs none.

**The database is on Neon's pooled endpoint.** That is PgBouncer in transaction mode in front of
HikariCP, which already pools. pgjdbc moves to server-side prepared statements after a few
executions and transaction pooling breaks them, so this surfaces under load rather than at
startup. Switch `DEEGEE_DB_URL` to the direct endpoint.

**There is no artist photo field.** Photos are placeholder portraits shipped in the repo.

**`deegee.ug` is not registered.** It is referenced in the build and in CORS but does not resolve.

**One artist, two accounts.** The own-music check matches the artist profile's owner, so a second
account could buy that artist's own catalogue. Closing it properly means identity checks rather
than a code change.

**iPhone background audio is untested on a real device.**
