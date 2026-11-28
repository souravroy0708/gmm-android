# GMM Organic: a shop that keeps selling when the backend is down

Status: implemented (app + backend), November 2026. Scope: 10–20 products, rural customers on slow or no internet.

## 1. Goal

A customer can open the app, see correct products, prices and photos, and place an order, whether or not:
- the phone has internet,
- the Django server is up,
- the phone has ever been online since install.

Non-goal: removing the backend. Orders, payments (UTR checks), GST invoices with sequential numbers and stock
must stay on one server. That is the one source of truth that can't be on 10,000 phones.

## 2. What was wrong before

| Problem | Effect |
| --- | --- |
| Only "no network at all" counted as offline | Django down (502/503/504, nginx page, Wi-Fi login page) made checkout fail; waiting orders were marked "failed" for good |
| An order saved after a failed send got a new idempotency key | Server saved it, reply lost, retry: a second order |
| Saved snapshot always beat the copy inside the APK | An app update with new prices showed old prices offline |
| Catalogue only came from Django | Django down: no price change could reach any phone |

## 3. Design

### 3.1 Two lanes
- **Catalogue lane**: categories, products, packs, prices, MRP, stock, doses, photos. Read-mostly, the same for
  everyone, safe to serve as static files.
- **Live lane**: payment details, PIN codes, delivery fees, banners, tips, minimum app version. From the server,
  else the last copy on the phone, else the JSON bundled in the APK.

### 3.2 Catalog pack (static files, no backend needed to read)
```
manifest.json    {"format":1, "seq":1795803276, "min_app_version":1, "files":{"products.csv":{"sha256":"…"}, …}}
categories.csv   slug,name,name_bn,kind,sort_order,id
products.csv     one row per pack: variant_id,sku,product_id,product_slug,…,price,mrp,stock,…,drawable,image,…
crop_doses.csv   product_slug,crop_name,…,dose_min,dose_max,unit,…
images/<slug>.webp
```
- **`seq`** = Unix seconds of the last catalogue change (`max(updated_at)` on the server). Same number in the API
  reply and in the pack made from the same data, so they compare exactly.
- **Checksums**: a half-uploaded or half-downloaded pack is never used; the phone retries later.
- **CSV** because the owner can edit it in Excel / Google Sheets, and it diffs well in git.

### 3.3 Sources on the phone (highest `seq` wins; tie → server)

1. Django API `catalog/` (live)
2. Static feed(s): GitHub Pages mirror, then nginx `media/catalog-pack/`
3. SQLite snapshot (last good catalogue)
4. Pack bundled in the APK (`assets/catalog/`)

Normally only the API is asked (one small, gzipped request; ~60 bytes when nothing changed). The static feed is asked
only when the server does not answer, and then costs one manifest request (a few hundred bytes) if nothing is newer.
Nothing is fetched in the background: catalogue checks happen when the app is opened or the network returns while
it is open, and photos load only when shown.

### 3.4 Safety rules
- **All or nothing.** Every row is validated on the phone (`CatalogPack.kt`) with the same rules as the build
  script and the server's choices (GST 0/5/12/18, unique SKU and ids, price > 0, MRP ≥ price…). One bad row
  rejects the whole pack; the phone keeps its last good catalogue and does not download that `seq` again.
- **Atomic save.** Catalogue and its metadata are written in one SQLite transaction; the server writes the pack
  in a temp folder and swaps it in.
- **Server has the last word on money.** `quote/` re-checks price, stock and PIN code before every online order.
  A stale phone at worst shows "price changed, confirm".
- **Server down = keep the work.** 5xx, 408, 429, timeouts and non-GMM replies queue the order; `SyncWorker`
  retries with back-off, using the same idempotency key, so there is never a duplicate.

### 3.5 Publishing flows
- **Admin (default):** any save of a product, pack, dose, photo or category republishes `media/catalog-pack/`
  once per transaction (`apps/catalog/signals.py`). A cron mirrors it to GitHub Pages
  (`tools/publish_catalog_mirror.sh`).
- **CSV-first:** edit `catalog-src/*.csv` → `scripts/catalog_pack.py build` (validate + seq + checksums) →
  `python manage.py import_catalog_pack catalog-src/` so the server agrees (matched by SKU).
- **APK copy:** `python manage.py export_catalog_pack app/src/main/assets/catalog/ --no-images` before a release.
  CI fails the build if it is invalid.

## 4. Failure table

| Failure | Browse | Prices update | Order |
| --- | --- | --- | --- |
| No internet | ✓ snapshot / APK copy | on reconnect | saved, sent automatically |
| Django crashed, nginx up | ✓ | ✓ nginx `media/catalog-pack/` | saved, sent when Django is back |
| Whole server down | ✓ | ✓ GitHub Pages mirror | saved, sent when the server is back |
| Bad CSV published | ✓ last good catalogue | refused (reason kept on the phone) | ✓ |
| Half-uploaded mirror | ✓ | retried later (checksum) | ✓ |

## 5. Known limits and next steps
- **Feed signing.** Checksums stop corruption, not a hacked host. Next: sign `manifest.json` (Ed25519) and
  ship the public key in the app.
- **Product ids.** A product added only in the CSV must also exist on the server (import step), otherwise the
  server rejects orders for it. The build script cannot know server ids.
- **Live lane while the server is down.** PIN codes and payment details are only as new as the phone's last
  contact with the server. Move them into the pack if they start changing often.
- **Phone clocks.** Only used as a fallback `seq` for old servers that do not send one.
