#!/usr/bin/env python3
"""GMM catalog pack tool: the CSV product catalogue that the Android app reads with NO backend.

A pack is a folder:
    manifest.json      format, seq (catalogue version, Unix seconds), checksums of every file
    categories.csv     slug,name,name_bn,kind,sort_order,id
    products.csv       one row per pack/variant (product columns repeat on each row of that product)
    crop_doses.csv     optional dose table for the crop calculator
    images/            optional product photos (products.csv "image" column = images/<file>)

Commands (Python 3.8+, no extra packages):

  # 1. Start: turn the server's catalogue JSON into editable CSVs (once, or to re-sync from Django)
  python3 scripts/catalog_pack.py from-json app/src/main/assets/catalog_seed.json catalog-src/
  #    or straight from the live server:
  curl -s https://shop.gmmdistributors.xyz/api/v1/catalog/ > /tmp/cat.json && \
    python3 scripts/catalog_pack.py from-json /tmp/cat.json catalog-src/

  # 2. Edit catalog-src/*.csv in Excel / Google Sheets / LibreOffice (save as "CSV UTF-8").

  # 3. Build: validate (same rules as the phone), stamp a new seq, write checksums.
  python3 scripts/catalog_pack.py build catalog-src/ app/src/main/assets/catalog/     # ships inside the APK
  python3 scripts/catalog_pack.py build catalog-src/ ../gmm-catalog/                   # static feed (GitHub Pages)

  # Review before publishing, and check any pack:
  python3 scripts/catalog_pack.py diff app/src/main/assets/catalog/ ../gmm-catalog/
  python3 scripts/catalog_pack.py check ../gmm-catalog/

IMPORTANT: variant_id and product_id are the ids on the GMM server (orders are placed with them).
New products must be created on the server first (Django admin), or imported there with
`python manage.py import_catalog_pack <pack>`, otherwise the server rejects orders for them.
"""
import argparse
import csv
import hashlib
import io
import json
import os
import re
import shutil
import sys
import time
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

FORMAT = 1
MAX_FILE_BYTES = 1_000_000
REQUIRED_FILES = ["categories.csv", "products.csv"]
OPTIONAL_FILES = ["crop_doses.csv"]
KINDS = {"fertilizer", "pesticide", "food", "ayush"}
DOSE_UNITS = {"KG_ACRE", "ML_LITRE", "L_ACRE", "G_TREE"}
GST_RATES = {0.0, 5.0, 12.0, 18.0}
SLUG = re.compile(r"^[a-z0-9]+(?:-[a-z0-9]+)*$")
DRAWABLE = re.compile(r"^[a-z][a-z0-9_]{0,59}$")

CATEGORY_COLUMNS = ["slug", "name", "name_bn", "kind", "sort_order", "id"]
PRODUCT_COLUMNS = [
    "variant_id", "sku", "product_id", "product_slug", "category_slug", "kind", "name", "name_bn",
    "pack_label", "pack_label_bn", "price", "mrp", "stock", "weight_kg", "gst_rate", "hsn_code", "is_active",
    "drawable", "image", "is_featured", "product_sort_order",
    "short_description", "short_description_bn", "description", "description_bn",
    "composition", "composition_bn", "benefits", "benefits_bn", "caution", "caution_bn", "license_no",
]
PRODUCT_REQUIRED = ["variant_id", "sku", "product_id", "product_slug", "category_slug", "name", "pack_label", "price", "stock"]
PRODUCT_FIELDS = [
    "product_id", "category_slug", "kind", "name", "name_bn", "short_description", "short_description_bn",
    "description", "description_bn", "composition", "composition_bn", "benefits", "benefits_bn",
    "caution", "caution_bn", "license_no", "drawable", "image", "is_featured", "product_sort_order",
]
DOSE_COLUMNS = ["product_slug", "crop_name", "crop_name_bn", "dose_min", "dose_max", "unit", "label_note", "label_note_bn"]


# ---------------------------------------------------------------- helpers

def die(msg):
    print(f"ERROR: {msg}", file=sys.stderr)
    sys.exit(1)


def sha256(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def read_table(data: bytes, name: str, problems: list):
    try:
        text = data.decode("utf-8-sig")
    except UnicodeDecodeError:
        problems.append(f"{name}: not UTF-8. In Excel use 'Save As > CSV UTF-8' (Bengali text needs it).")
        return None, []
    rows = list(csv.reader(io.StringIO(text, newline="")))
    if not rows:
        problems.append(f"{name}: empty file")
        return None, []
    header = [h.strip().lower() for h in rows[0]]
    if len(set(header)) != len(header):
        problems.append(f"{name}: a column appears twice in the header row")
    out = []
    for i, r in enumerate(rows[1:], start=2):
        if all(not c.strip() for c in r):
            continue
        if len(r) > len(header) and any(c.strip() for c in r[len(header):]):
            problems.append(f"{name} line {i}: more values than columns (a comma inside text must be in quotes)")
            continue
        out.append((i, {h: (r[j].strip() if j < len(r) else "") for j, h in enumerate(header)}))
    return header, out


def num(v):
    if v is None:
        return None
    v = v.replace("₹", "").replace(",", "").strip()
    try:
        x = float(v)
        return x if x == x and x not in (float("inf"), float("-inf")) else None
    except ValueError:
        return None


def intval(v):
    try:
        return int(str(v).strip())
    except (TypeError, ValueError):
        return None


def boolval(v, default):
    v = (v or "").strip().lower()
    if not v:
        return default
    return v in {"1", "true", "yes", "y", "on", "হ্যাঁ"}


def fmt_num(x):
    if x is None:
        return ""
    x = float(x)
    return str(int(x)) if x == int(x) else f"{x:g}"


def write_csv(path: Path, columns, rows, bom=False):
    buf = io.StringIO(newline="")
    w = csv.writer(buf, lineterminator="\n")
    w.writerow(columns)
    for r in rows:
        w.writerow([r.get(c, "") for c in columns])
    path.write_bytes((("\ufeff" if bom else "") + buf.getvalue()).encode("utf-8"))


# ---------------------------------------------------------------- validation (mirror of CatalogPack.kt)

def validate(files: dict):
    """files: name -> bytes. Returns (problems, summary dict)."""
    problems = []
    for name in REQUIRED_FILES:
        if name not in files:
            problems.append(f"{name} is missing")
    for name, b in files.items():
        if len(b) > MAX_FILE_BYTES:
            problems.append(f"{name} is larger than {MAX_FILE_BYTES // 1000} KB")
    if problems:
        return problems, {}

    # categories
    header, rows = read_table(files["categories.csv"], "categories.csv", problems)
    cats = {}
    if header is not None:
        for col in ("slug", "name", "kind"):
            if col not in header:
                problems.append(f'categories.csv: column "{col}" is missing')
        if not problems:
            for line, r in rows:
                at = f"categories.csv line {line}"
                if not SLUG.match(r["slug"]):
                    problems.append(f'{at}: slug "{r["slug"]}" must be lower-case letters, numbers and dashes')
                    continue
                if r["slug"] in cats:
                    problems.append(f'{at}: category "{r["slug"]}" is listed twice')
                if r["kind"].lower() not in KINDS:
                    problems.append(f'{at}: kind "{r["kind"]}" must be one of {", ".join(sorted(KINDS))}')
                if not r["name"]:
                    problems.append(f"{at}: name is empty")
                cats[r["slug"]] = r

    # doses
    doses = {}
    if "crop_doses.csv" in files:
        header, rows = read_table(files["crop_doses.csv"], "crop_doses.csv", problems)
        if header is not None:
            missing = [c for c in ("product_slug", "crop_name", "dose_min", "unit") if c not in header]
            for c in missing:
                problems.append(f'crop_doses.csv: column "{c}" is missing')
            if not missing:
                for line, r in rows:
                    at = f"crop_doses.csv line {line}"
                    mn, mx = num(r.get("dose_min")), num(r.get("dose_max")) if r.get("dose_max") else None
                    if mn is None or mn <= 0:
                        problems.append(f"{at}: dose_min must be a number above 0")
                    elif r.get("dose_max") and (mx is None or mx < mn):
                        problems.append(f"{at}: dose_max must be empty or at least dose_min")
                    elif r.get("unit", "").upper() not in DOSE_UNITS:
                        problems.append(f"{at}: unit must be one of {', '.join(sorted(DOSE_UNITS))}")
                    else:
                        doses.setdefault(r["product_slug"], []).append(r)

    # products
    header, rows = read_table(files["products.csv"], "products.csv", problems)
    products = {}
    if header is not None:
        for c in PRODUCT_REQUIRED:
            if c not in header:
                problems.append(f'products.csv: column "{c}" is missing')
        if not any(p.startswith("products.csv: column") for p in problems):
            groups = {}
            for line, r in rows:
                groups.setdefault(r["product_slug"], []).append((line, r))
            vids, skus, pids = {}, {}, {}
            for slug, items in groups.items():
                first = items[0][0]
                if not SLUG.match(slug):
                    problems.append(f'products.csv line {first}: product_slug "{slug}" must be lower-case letters, numbers and dashes')
                    continue
                f = {}
                for line, r in items:
                    for col in PRODUCT_FIELDS:
                        v = r.get(col, "")
                        if not v:
                            continue
                        if col not in f:
                            f[col] = v
                        elif f[col] != v:
                            problems.append(f'products.csv line {line}: "{col}" differs from the first row of {slug}. '
                                            f"Keep product details the same on every pack row (or leave them blank).")
                at = f"products.csv ({slug}, line {first})"
                pid = intval(f.get("product_id"))
                if not pid or pid <= 0:
                    problems.append(f"{at}: product_id must be a whole number (the product's id on the GMM server)")
                elif pid in pids and pids[pid] != slug:
                    problems.append(f"{at}: product_id {pid} is also used by {pids[pid]}")
                else:
                    pids[pid] = slug
                cat = cats.get(f.get("category_slug", ""))
                if cat is None:
                    problems.append(f'{at}: category_slug "{f.get("category_slug", "")}" is not in categories.csv')
                kind = (f.get("kind") or (cat["kind"] if cat else "fertilizer")).lower()
                if kind not in KINDS:
                    problems.append(f'{at}: kind "{kind}" must be one of {", ".join(sorted(KINDS))}')
                if not f.get("name"):
                    problems.append(f"{at}: name is empty")
                img = f.get("image", "")
                if img and not img.startswith(("https://", "http://")) and (".." in img or img.startswith("/")):
                    problems.append(f'{at}: image "{img}" must be a web link or a file inside the pack (images/...)')
                if f.get("drawable") and not DRAWABLE.match(f["drawable"]):
                    problems.append(f'{at}: drawable "{f["drawable"]}" is not a valid picture name')
                live = 0
                for line, r in items:
                    vat = f"products.csv line {line}"
                    vid = intval(r.get("variant_id"))
                    price, stock = num(r.get("price")), intval(r.get("stock"))
                    mrp = num(r.get("mrp")) if r.get("mrp") else None
                    gst = num(r.get("gst_rate")) if r.get("gst_rate") else 5.0
                    weight = num(r.get("weight_kg")) if r.get("weight_kg") else 0.0
                    if not vid or vid <= 0:
                        problems.append(f"{vat}: variant_id must be a whole number (the pack's id on the GMM server)")
                    elif vid in vids:
                        problems.append(f"{vat}: variant_id {vid} is used twice")
                    else:
                        vids[vid] = line
                    sku = r.get("sku", "")
                    if not sku:
                        problems.append(f"{vat}: sku is empty")
                    elif sku.upper() in skus:
                        problems.append(f"{vat}: sku {sku} is used twice (also line {skus[sku.upper()]})")
                    else:
                        skus[sku.upper()] = line
                    if not r.get("pack_label"):
                        problems.append(f"{vat}: pack_label is empty (e.g. 1 kg Pack)")
                    if price is None or price <= 0:
                        problems.append(f"{vat}: price must be a number above 0 (no ₹ sign or commas)")
                    if r.get("mrp") and (mrp is None or (price is not None and mrp < price)):
                        problems.append(f"{vat}: mrp must be empty or at least the price")
                    if stock is None or stock < 0:
                        problems.append(f"{vat}: stock must be a whole number, 0 or more")
                    if gst is None or gst not in GST_RATES:
                        problems.append(f"{vat}: gst_rate must be one of 0, 5, 12, 18")
                    if weight is None or weight < 0:
                        problems.append(f"{vat}: weight_kg must be a number (0 if unknown)")
                    if boolval(r.get("is_active"), True):
                        live += 1
                if live:
                    products[slug] = {"rows": items, "fields": f}
            for s in doses:
                if s not in groups:
                    problems.append(f'crop_doses.csv: product_slug "{s}" is not in products.csv')
            if not problems and not products:
                problems.append("products.csv has no products")
    return problems, {"products": products, "categories": cats}


def read_pack(d: Path):
    mf = d / "manifest.json"
    if not mf.exists():
        die(f"{mf} not found")
    manifest = json.loads(mf.read_text(encoding="utf-8-sig"))
    files = {}
    for name in REQUIRED_FILES + OPTIONAL_FILES:
        if name in manifest.get("files", {}):
            p = d / name
            if not p.exists():
                die(f"{p} is listed in manifest.json but missing")
            files[name] = p.read_bytes()
    return manifest, files


# ---------------------------------------------------------------- commands

def cmd_from_json(a):
    src = json.loads(Path(a.json).read_text(encoding="utf-8-sig"))
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    cats = [{"slug": c["slug"], "name": c.get("name", ""), "name_bn": c.get("name_bn", ""), "kind": c.get("kind", "fertilizer"),
             "sort_order": c.get("sort_order", ""), "id": c.get("id", "")} for c in src.get("categories", [])]
    prows, drows = [], []
    for p in src.get("products", []):
        for i, v in enumerate(p.get("variants", [])):
            row = {
                "variant_id": v["id"], "sku": v.get("sku", ""), "product_id": p["id"], "product_slug": p["slug"],
                "pack_label": v.get("label", ""), "pack_label_bn": v.get("label_bn", ""), "price": fmt_num(v.get("price")),
                "mrp": fmt_num(v.get("mrp")), "stock": v.get("stock", 0), "weight_kg": fmt_num(v.get("weight_kg", 0)),
                "gst_rate": fmt_num(v.get("gst_rate", 5)), "hsn_code": v.get("hsn_code", ""),
                "is_active": "1" if v.get("is_active", True) else "0",
            }
            if i == 0 or not a.compact:  # product details on every row (default) or only the first (--compact)
                row.update({
                    "category_slug": p.get("category_slug", ""), "kind": p.get("kind", ""), "name": p.get("name", ""),
                    "name_bn": p.get("name_bn", ""), "drawable": p.get("drawable_name", ""), "image": p.get("image_url", ""),
                    "is_featured": "1" if p.get("is_featured") else "0", "product_sort_order": p.get("sort_order", ""),
                    "short_description": p.get("short_description", ""), "short_description_bn": p.get("short_description_bn", ""),
                    "description": p.get("description", ""), "description_bn": p.get("description_bn", ""),
                    "composition": p.get("composition", ""), "composition_bn": p.get("composition_bn", ""),
                    "benefits": " | ".join(p.get("benefits", [])), "benefits_bn": " | ".join(p.get("benefits_bn", [])),
                    "caution": p.get("caution", ""), "caution_bn": p.get("caution_bn", ""), "license_no": p.get("license_no", ""),
                })
            else:
                row.update({"category_slug": p.get("category_slug", "")})
            prows.append(row)
        for d in p.get("crop_doses", []):
            drows.append({"product_slug": p["slug"], "crop_name": d.get("crop_name", ""), "crop_name_bn": d.get("crop_name_bn", ""),
                          "dose_min": fmt_num(d.get("dose_min")), "dose_max": fmt_num(d.get("dose_max")), "unit": d.get("unit", ""),
                          "label_note": d.get("label_note", ""), "label_note_bn": d.get("label_note_bn", "")})
    write_csv(out / "categories.csv", CATEGORY_COLUMNS, cats, bom=True)
    write_csv(out / "products.csv", PRODUCT_COLUMNS, prows, bom=True)
    write_csv(out / "crop_doses.csv", DOSE_COLUMNS, drows, bom=True)
    # Remember the server's catalogue version: if the CSVs are built unchanged, the pack keeps the server's seq
    # (so it never looks "newer" than the live server). Any edit gets a fresh seq at build time.
    src_seq = int(src.get("seq") or 0)
    (out / ".source.json").write_text(json.dumps({
        "seq": src_seq, "server_version": src.get("version", ""),
        "sha256": {n: sha256((out / n).read_bytes().decode("utf-8-sig").replace("\r\n", "\n").encode("utf-8"))
                   for n in ("categories.csv", "products.csv", "crop_doses.csv")},
    }, indent=1) + "\n", encoding="utf-8")
    print(f"Wrote {out}/categories.csv ({len(cats)}), products.csv ({len(prows)} packs), crop_doses.csv ({len(drows)})")


def localize_images(src: Path, out: Path, rows_bytes: bytes) -> bytes:
    """Download http(s) product photos into out/images/ so the feed host serves them too (backend-free)."""
    text = rows_bytes.decode("utf-8-sig")
    rows = list(csv.reader(io.StringIO(text, newline="")))
    header = [h.strip().lower() for h in rows[0]]
    if "image" not in header:
        return rows_bytes
    ix, sx = header.index("image"), header.index("product_slug")
    (out / "images").mkdir(exist_ok=True)
    done = {}
    for r in rows[1:]:
        if ix < len(r) and r[ix].startswith(("https://", "http://")):
            url = r[ix]
            if url not in done:
                ext = os.path.splitext(url.split("?")[0])[1].lower() or ".webp"
                name = f"images/{r[sx]}{ext}"
                try:
                    with urllib.request.urlopen(url, timeout=30) as resp:
                        (out / name).write_bytes(resp.read())
                    done[url] = name
                    print(f"  photo {url} -> {name}")
                except Exception as e:  # keep the link; the phone will load it online
                    print(f"  WARNING: could not download {url}: {e}")
                    done[url] = url
            r[ix] = done[url]
    buf = io.StringIO(newline="")
    csv.writer(buf, lineterminator="\n").writerows(rows)
    return buf.getvalue().encode("utf-8")


def cmd_build(a):
    src, out = Path(a.src), Path(a.out)
    files = {}
    for name in REQUIRED_FILES + OPTIONAL_FILES:
        p = src / name
        if p.exists():
            files[name] = p.read_bytes()
    problems, summary = validate(files)
    if problems:
        print(f"Pack NOT built: {len(problems)} problem(s):", file=sys.stderr)
        for p in problems[:50]:
            print("  - " + p, file=sys.stderr)
        sys.exit(1)

    out.mkdir(parents=True, exist_ok=True)
    prev_seq = 0
    if (out / "manifest.json").exists():
        prev_seq = int(json.loads((out / "manifest.json").read_text(encoding="utf-8-sig")).get("seq", 0))
    seq = a.seq or 0
    origin = src / ".source.json"
    if not seq and origin.exists():
        o = json.loads(origin.read_text(encoding="utf-8"))
        norm = {n: sha256(b.decode("utf-8-sig").replace("\r\n", "\n").encode("utf-8")) for n, b in files.items()}
        if o.get("seq") and norm == {n: h for n, h in o.get("sha256", {}).items() if n in norm} and len(norm) == len(o.get("sha256", {})):
            seq = int(o["seq"])  # untouched copy of the server catalogue: keep the server's version
            print(f"CSVs unchanged since from-json: keeping the server's seq {seq}")
    seq = seq or int(time.time())
    if seq <= prev_seq:
        if a.seq:
            die(f"--seq {seq} must be higher than the published seq {prev_seq} (phones ignore older or equal packs)")
        seq = prev_seq + 1

    if a.localize_images:
        files["products.csv"] = localize_images(src, out, files["products.csv"])
    # copy referenced pack images (images/...)
    _, rows = read_table(files["products.csv"], "products.csv", [])
    for _, r in rows:
        img = r.get("image", "")
        if img and not img.startswith(("https://", "http://")):
            s, d = src / img, out / img
            if s.exists() and s.resolve() != d.resolve():
                d.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(s, d)
            elif not d.exists():
                die(f"image {img} is referenced in products.csv but not found in {src}")

    manifest = {
        "format": FORMAT, "seq": seq,
        "generated_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "min_app_version": a.min_app_version, "source": "csv",
        "files": {},
    }
    for name, b in files.items():
        b = b.decode("utf-8-sig").replace("\r\n", "\n").encode("utf-8")  # normalized: UTF-8, no BOM, LF
        (out / name).write_bytes(b)
        manifest["files"][name] = {"sha256": sha256(b), "bytes": len(b)}
    for name in OPTIONAL_FILES:
        if name not in files and (out / name).exists():
            (out / name).unlink()
    # manifest last: a feed host that serves half-copied files is caught by the checksums
    (out / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    print(f"Built {out}: seq {seq}, {len(summary['products'])} products, {sum(len(p['rows']) for p in summary['products'].values())} packs")


def cmd_check(a):
    d = Path(a.pack)
    manifest, files = read_pack(d)
    problems = []
    if manifest.get("format") != FORMAT:
        problems.append(f"format {manifest.get('format')} (expected {FORMAT})")
    if int(manifest.get("seq", 0)) <= 0:
        problems.append("seq must be a positive number")
    for name, b in files.items():
        if manifest["files"][name].get("sha256") != sha256(b):
            problems.append(f"{name}: checksum does not match manifest.json (edited after build? run build again)")
    p2, summary = validate(files)
    problems += p2
    if problems:
        print(f"{d}: {len(problems)} problem(s):", file=sys.stderr)
        for p in problems[:50]:
            print("  - " + p, file=sys.stderr)
        sys.exit(1)
    print(f"{d}: OK  seq {manifest['seq']}  {len(summary['products'])} products")


def _prices(d: Path):
    _, files = read_pack(d)
    _, rows = read_table(files["products.csv"], "products.csv", [])
    return {r["variant_id"]: r for _, r in rows}


def cmd_diff(a):
    old, new = _prices(Path(a.old)), _prices(Path(a.new))
    changes = 0
    for vid in sorted(set(old) | set(new), key=lambda x: int(x) if x.isdigit() else 0):
        o, n = old.get(vid), new.get(vid)
        label = (n or o).get("sku", vid)
        if o is None:
            print(f"+ NEW   {label}  {n.get('name') or n['product_slug']} {n['pack_label']}  ₹{n['price']}  stock {n['stock']}")
        elif n is None:
            print(f"- GONE  {label}  {o['product_slug']} {o['pack_label']}")
        else:
            diffs = [f"{k}: {o.get(k)} -> {n.get(k)}" for k in ("price", "mrp", "stock", "is_active", "pack_label")
                     if (o.get(k) or "") != (n.get(k) or "")]
            if diffs:
                print(f"~ {label}  " + "; ".join(diffs))
            else:
                continue
        changes += 1
    print(f"{changes} pack(s) changed")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("from-json", help="server catalogue JSON -> editable CSVs")
    p.add_argument("json"); p.add_argument("out")
    p.add_argument("--compact", action="store_true", help="product details only on the first row of each product")
    p.set_defaults(fn=cmd_from_json)
    p = sub.add_parser("build", help="validate CSVs and write a pack (manifest + checksums)")
    p.add_argument("src"); p.add_argument("out")
    p.add_argument("--seq", type=int, help="catalogue version (default: now, Unix seconds)")
    p.add_argument("--min-app-version", type=int, default=1)
    p.add_argument("--localize-images", action="store_true", help="download http(s) photos into the pack's images/")
    p.set_defaults(fn=cmd_build)
    p = sub.add_parser("check", help="verify a built pack")
    p.add_argument("pack"); p.set_defaults(fn=cmd_check)
    p = sub.add_parser("diff", help="show price/stock changes between two packs")
    p.add_argument("old"); p.add_argument("new"); p.set_defaults(fn=cmd_diff)
    a = ap.parse_args()
    a.fn(a)


if __name__ == "__main__":
    main()
