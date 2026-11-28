# GMM Organic — Native Android App (`gmm-android`)



Kotlin + Jetpack Compose app for **GMM Distributors Private Limited** (Arambagh, Hooghly, West Bengal).
Same architecture as `bas1minute-android` (single Activity, `AppController` state holder, `Repo` + SQLite cache,
HMAC-signed API calls). Everything the customer buys comes **from the GMM Django backend** (`gmm`), with a backend-free static catalogue as fallback:
products, prices, stock, delivery PIN codes, addresses, orders, payments and GST invoices.

## What the customer can do

1. Browse in Bengali (default) or English: three picture categories (organic fertilizer, bio-pesticide,
   organic food), search, 2-column product grid with real stock, crop dose calculator.
   Returning customers get a one-tap **"Order the same again"** card.
2. Order **without signing in** (and without internet: the order is sent when the phone reconnects).
   Optionally sign in / create an account with mobile number + password (same account as the website).
3. Delivery details typed once and remembered; members can keep up to 10 saved addresses.
4. Place an order: GST-inclusive prices, delivery fee from the PIN code, one active order at a time.
5. Pay **without a payment gateway**:
   - **UPI**: "Pay with UPI app" opens GPay / PhonePe / Paytm / BHIM with GMM's UPI ID and the amount filled in
     (`upi://pay`), then the customer types the 12-digit UTR in the app.
   - **Bank transfer** (NEFT/IMPS): account details with one-tap copy, then the reference number.
   - **Cash on delivery** where the PIN code and COD limits allow it.
6. Track the order (Placed → Confirmed → Packed → Dispatched → Delivered) and payment status
   (awaiting / UTR sent / verified / rejected with reason).
7. Open the **GST tax invoice** issued by the server (real `GMM/2026-27/0001` numbers, CGST+SGST or IGST)
   and share or save it as a **PDF**.
8. Optionally message GMM on WhatsApp; edit details; sign out; **delete account** (Play Store requirement).

Payment options only appear once the owner fills UPI / bank details in the admin (*Business settings*).
No payment details are hard-coded in the app.

## Offline-first, and the shop keeps working when the backend is down

**Catalogue sources** (the one with the highest catalogue `seq` wins; see `catalog/CatalogStore.kt`):

| # | Source | When it matters |
| --- | --- | --- |
| 1 | Django API `catalog/` | normal day: live prices, stock, payment details, PIN codes, banners |
| 2 | **Static catalog pack** (CSV feed on GitHub Pages / nginx `media/catalog-pack/`) | **Django is down**: prices and photos still update |
| 3 | SQLite snapshot on the phone | no internet |
| 4 | Pack bundled in the APK (`assets/catalog/`) | first launch offline, or an app update with newer prices |

A pack (`manifest.json` + `categories.csv` + `products.csv` + `crop_doses.csv` + `images/`) is accepted whole or not
at all: checksums and every row are validated on the phone (`catalog/CatalogPack.kt`), a bad sheet is refused and the
phone keeps its last good catalogue. The server still re-checks price and stock at checkout (`quote/`).

| Situation | What the app does |
| --- | --- |
| App opened / network back while open | One small call to the API (~60 bytes when nothing changed, gzip otherwise). The static feed is asked **only if the server does not answer** |
| Order online | Live price/stock check (`quote/`); if changed, cart is updated and the customer confirms once |
| No internet **or GMM server down** (5xx, timeout, proxy/captive-portal page) | Order saved as "waiting"; sent automatically by `SyncWorker` with back-off; same idempotency key, so a lost reply never makes a second order |
| Send fails for a business reason (e.g. sold out) | Order shows "could not be sent" with the reason: *Fix in cart* or *Delete* |
| Photos | Loaded only when shown on screen, then kept on the phone. Nothing downloads in the background |

**Feeds** are set at build time: `-PGMM_CATALOG_FEEDS=https://<you>.github.io/gmm-catalog/,https://shop.gmmdistributors.xyz/media/catalog-pack/`
(or the GitHub Actions variable `GMM_CATALOG_FEEDS`). Default: the Django server's media copy.

**Editing the catalogue as CSV** (Excel / Google Sheets, save as *CSV UTF-8*):
```bash
python3 scripts/catalog_pack.py from-json app/src/main/assets/catalog_seed.json catalog-src/   # or from the live API
#   edit catalog-src/*.csv  (variant_id / product_id = ids on the server; SKU must stay unique)
python3 scripts/catalog_pack.py build catalog-src/ app/src/main/assets/catalog/   # bundled in the next APK
python3 scripts/catalog_pack.py diff  <old pack> <new pack>                         # review price/stock changes
```
Then load the same CSVs into Django (`python manage.py import_catalog_pack catalog-src/`), so orders and the app agree.
When prices are edited in the Django admin instead, the server republishes `media/catalog-pack/` by itself.

**Release step:** refresh the bundled copies from the live server before building:
```bash
python manage.py export_app_catalog <path>/gmm-android/app/src/main/assets/catalog_seed.json
python manage.py export_catalog_pack <path>/gmm-android/app/src/main/assets/catalog/ --no-images
```
CI refuses to build if `assets/catalog/` is invalid (`scripts/catalog_pack.py check`).

## After ordering: talk to the Director on WhatsApp

GMM is small: Director Chikur Kumar Ray approves every order himself. The app makes WhatsApp the clear next step
(`ui/Director.kt`):

- **Order placed screen:** *Step 1: Tell the Director* (big green WhatsApp button + Call), then *Step 2: pay / wait*.
- **Order saved offline:** the same card; WhatsApp keeps the message and sends it when the phone gets data.
- **Order details:** the Director card stays on top until the order is delivered or cancelled ("✓ Sent on WhatsApp,
  send again or call" once sent from this phone).
- **My Orders:** a reminder bar at the top, and a *Tell the Director* button on every active order.
- **Checkout:** a reminder above *Place order* that the Director confirms every order on WhatsApp.

The WhatsApp message opens in the customer's language with the ask first, so the Director's notification preview
reads: "I have placed order GMM-… Please review and approve it, and tell me the delivery date", followed by
items, address, total and payment. The number comes from Admin → Business settings → WhatsApp number.

## Daily organic tip (10 AM and 7 PM IST), fully on the phone

Two notifications a day with one fact about organic farming, bio-pesticides, soil or organic food, ending with a
"try our product" line and a **Shop now** button that opens the matching category or product. No server, no Firebase,
no internet needed (`DailyTips.kt`).

- **Content:** `app/src/main/assets/organic_tips.tsv`: 301 tips in English and Bengali (~150 days at 2 a day).
  Every phone shows each tip once before any repeat, from a random starting point. Column 2 picks the Shop button
  target (`A`, `S`, `H`, `F`, `P`, `O`, or one product: `NEEM`, `TRICHO`, `BEAU`, `VERMI`, `RICE`, `OIL`, `HONEY`, `GUR`).
  Add tips at the end with the next id (never renumber), then run `python3 scripts/check_tips.py` (CI runs it too).
- **Timing:** one non-wakeup alarm (`AlarmManager.RTC`). It never wakes a sleeping phone: the tip appears the next time
  the phone is awake after 10:00 / 19:00 India time (whatever the phone's time zone). No exact-alarm permission,
  nothing runs in between. A slot never shows twice; a tip more than 3 hours late is skipped (no tips at midnight);
  a missed tip is just missed. Re-armed when it fires, after reboot, app update and clock / time-zone change.
- **Turning it off:** Profile → Notifications → *Daily organic tip*, the **Turn off** button on the notification,
  or Android settings → channel *Daily organic tip*. Needs the notification permission (asked after onboarding).
- **Limits:** a phone that stays asleep from 10:00 to 13:00 skips the morning tip; some phone makers' battery
  savers (Xiaomi, Vivo, Oppo…) may hold back alarms of rarely opened apps. Both are accepted: no battery cost.

## Battery and data: what runs when the app is closed

Almost nothing, on purpose (farmers' phones are old, data is slow and costly):

| Runs when the app is closed | When | Cost |
| --- | --- | --- |
| `SyncWorker` (WorkManager, one-shot) | **only while an order is waiting on the phone**; Android starts it when a network appears | a few small requests, at most 5 tries (10, 20, 40, 80 min apart), then it stops and the app sends the order on next open |
| Daily tip alarm (`DailyTips`) | ~10:00 and ~19:00 IST, non-wakeup | none: never wakes the phone, no network |
| Firebase push (if `google-services.json` is set) | when the server sends an order update or campaign | Google Play services' shared connection, not this app |

Removed: the 6-hourly `StatusWorker` polling (it is cancelled on phones that had it), background catalogue refresh,
background photo downloads, background sending of problem reports (they go on the next app open with internet).
While the app is open it listens for "network is back" to send waiting orders and refresh prices; that listener is
removed when the app goes to the background.

## Website backup on GitHub Pages (`docs/`)

`docs/` is a full copy of the GMM website (gmmdistributors.xyz): every page, product, blog post, image and the
Google verification file. GitHub Pages serves it free, so the website stays online if the hosting is down or the
domain is not renewed. Internal notes live in `design/`, not `docs/`, because everything in `docs/` is public.

One-time: GitHub → this repository → Settings → Pages → *Deploy from a branch* → `main`, folder `/docs` → Save.
The site appears at `https://<your-user>.github.io/<repo>/` within a few minutes.
(Pages on a **private** repository needs a paid GitHub plan, and the published site is public either way.)

After every website change, rebuild and commit (pushing `docs/` does not trigger an APK build):
```bash
python3 scripts/build_site_backup.py ../gmm-distributors-website docs
```
- **Domain alive (default):** the copy still names gmmdistributors.xyz as the main address (canonical tags,
  sitemap, share buttons), so Google does not treat the backup as a competing duplicate.
- **Domain gone:** rebuild with the Pages address, so search engines, share buttons and the sitemap point to it:
  `python3 scripts/build_site_backup.py ../gmm-distributors-website docs --site-url https://<you>.github.io/<repo>/`
- The script makes home links work under `/<repo>/`, drops the Netlify-only `_redirects`, adds `.nojekyll` and a
  `404.html`, leaves out unused backup photos and resizes very large photos (6.4 MB → 3.0 MB of images).
- Want to keep a custom domain but move it to GitHub Pages? Add it under Settings → Pages → Custom domain.

## Brand, icon and polish

- **App icon**: the GMM badge as an adaptive icon (white background, logo inside the 66dp safe zone so
  circle / squircle / rounded-square launchers never clip the ring), a monochrome layer for Android 13+
  themed icons, round icon and legacy PNGs for every density (`res/mipmap-*`).
- **Splash screen**: GMM badge on forest green (`drawable-xxxhdpi/splash_logo.png`, Android 12+ splash API).
- **App name** under the icon: "GMM Organic", or "জিএমএম অর্গানিক" on Bengali phones.
- **Play Store icon**: `GMM-PlayStore-icon-512.png` (512×512, upload in Play Console > Store listing).
- Motion and feel: skeleton shimmer while loading, press-scale on product cards, haptic tick on
  add to cart, full-screen "Order placed" moment with one clear next step (Pay now / View order).

## Mandatory updates
Google Play in-app updates (IMMEDIATE) on every app open/resume, plus a server minimum version
(Admin → Business settings → android min version). Offline the app keeps working; the update is enforced once online.
See `GMM-PlayStore-Launch.md` for the full launch sheet.

## Building for Google Play (same as Bas1Minute)
One-time, on your computer inside this repo:
```bash
./scripts/install-gh.sh        # only if `gh --version` is older than 2.20
./scripts/setup-signing.sh     # creates the signing key in ~/gmm-signing and uploads the 4 GMM_KEYSTORE_* secrets
```
**Back up `~/gmm-signing`** (password manager / private cloud). Then every push to `main` produces:
| Artifact | Use |
|---|---|
| `GMM-Organic-play-bundle-v1.0.N` | the **.aab** to upload to Google Play |
| `GMM-Organic-mapping-v1.0.N` | `mapping.txt` for readable crash reports in Play Console |
| `GMM-Organic-v1.0.N` | APK for test phones (also published as a GitHub Release `GMMOrganic.apk`) |
`./scripts/get-play-bundle.sh` starts a build and downloads all three into `./dist`.
Update the repo from a new zip with `./update-from-zip.sh ~/Downloads/gmm-android-latest.zip` (it also deletes removed files).

## Release checklist (Play Store)

1. Repository secrets for signing: `GMM_KEYSTORE_PATH`, `GMM_KEYSTORE_PASSWORD`, `GMM_KEY_ALIAS`, `GMM_KEY_PASSWORD`
   (`scripts/setup-signing.sh`). Keep the keystore backed up: losing it means you can never update the app.
2. Build `./gradlew bundleRelease` (or the GitHub Actions workflow) → upload the `.aab`.
3. Play Console: store listing (Bengali + English), 512 icon, screenshots, privacy policy URL,
   Data safety form (collects: name, phone number, address, purchase history; no location, no contacts),
   account-deletion URL or in-app path (Profile → My details → Delete account).
4. Internal testing track with 5–10 real customers first, then production.
5. Raise *Business settings → android min version* on the server only when an old build must stop working.

## Owner side (Django admin)

Set prices, GST, HSN and stock in **Catalogue > Prices & stock**; switch packs or products on/off;
upload product photos; confirm / pack / dispatch / deliver / cancel orders; verify or reject UTRs in
**Payments**; issue invoices. The app picks up every change on its next refresh (app start / resume / pull).

## Servers

| Build | Server | Change it |
| --- | --- | --- |
| Debug | `http://10.0.2.2:8000` (your laptop from the emulator) | Profile → *Developer: server*, or `-PGMM_DEBUG_SERVER=http://192.168.1.5:8000` |
| Release | `https://shop.gmmdistributors.xyz` | `./gradlew assembleRelease -PGMM_SERVER=https://your.domain` |

Release builds are HTTPS-only and cannot change server. For a real phone on Wi-Fi run Django with
`python manage.py runserver 0.0.0.0:8000` and add your laptop's IP to `ALLOWED_HOSTS`.

## Project layout

```
app/src/main/java/com/gmmdistributors/app/
  MainActivity.kt      UPI pay intent, PDF invoice sharing, WhatsApp, dialer, clipboard
  AppController.kt     App state: account, catalogue, cart (stock-checked), addresses, orders, invoice
  AdvisoryContent.kt   Krishi Paramarsha: 5 crop guides, calendar, daily tips (bundled content)
  InvoicePdf.kt        A4 tax invoice drawn with Android's PdfDocument
  LocalDb.kt           SQLite: cart, catalogue snapshot, orders, orders waiting to be sent, cached API responses
  SyncWorker.kt        WorkManager job: sends saved orders and refreshes the catalogue when a network appears
  Prefs.kt             Language, theme, debug server URL
  ThoughtCard.kt       1080x1350 thought-card poster
  api/
    Api.kt             HTTP client, Bearer token + HMAC-SHA256 signing (X-GMM-Time/Nonce/Sign)
    Repo.kt            All /api/v1/ calls + offline cache
    Models.kt          JSON models (SiteConfig, Product, Variant, Address, Order, Invoice, Me)
    SecretStore.kt     Token and signing secret encrypted with Android Keystore (AES-GCM)
  ui/
    AuthScreen.kt      Sign in / create account
    ShopTab.kt         Catalogue, product detail, dose calculator, stock-aware add to cart
    CartCheckoutTab.kt Cart, addresses, payment method, checkout checks
    OrdersTab.kt       Orders, order detail (pay + UTR + timeline), invoice
    ProfileTab.kt      Account, addresses, language/theme, company pages, delete account
    AdvisoryTab.kt, MainShell.kt, Components.kt (remote product photos), Theme.kt, I18n.kt
```

The API contract is documented in the backend README (`gmm/README.md`, section *Android app API*).

## How to Build & Run

### Option A: Android Studio
1. Unzip `gmm-android-latest.zip` and open the `gmm-android` folder in **Android Studio**.
2. Let Gradle sync.
3. Connect your Android phone (or emulator) and press **Run**, or choose **Build → Build APK(s)**.

### Option B: GitHub Actions (No Android Studio Needed)
1. Push this folder to a GitHub repository on the `main` branch.
2. Open the **Actions** tab — `.github/workflows/build-apk.yml` automatically compiles the APK and uploads `GMM-Organic-v1.0.N.apk` as a downloadable artifact.
