#!/usr/bin/env python3
"""Copy the GMM website (gmm-distributors-website) into docs/ so GitHub Pages serves a full backup of it.

    python3 scripts/build_site_backup.py ../gmm-distributors-website docs
    #   GitHub: Settings > Pages > Deploy from a branch > main, folder /docs

While gmmdistributors.xyz is alive the copy keeps pointing search engines (canonical, sitemap, share links) at the
domain, so Google does not see two competing sites. If the domain stops (not renewed, hosting down for long),
rebuild with the GitHub Pages address so everything points at the backup:

    python3 scripts/build_site_backup.py ../gmm-distributors-website docs --site-url https://<you>.github.io/<repo>/

What the copy changes (the website folder itself is never modified):
  - links to the home page ("/") become "index.html": on github.io/<repo>/ a "/" would leave the site
  - with --site-url: every https://gmmdistributors.xyz/ address (canonical, og:image, JSON-LD, share buttons,
    sitemap.xml, robots.txt, llms.txt) becomes the new address
  - Netlify-only files (_redirects) are dropped; .nojekyll and a 404.html that sends visitors home are added
  - backup images nobody links to (bkp_*, Bkp-*) are left out, and very large photos are resized (same file name
    and format) so the site opens faster on slow village internet. Use --keep-images to copy them unchanged.
Run it again after every website change, then commit docs/.
"""
import argparse
import re
import shutil
import sys
from pathlib import Path

DOMAIN = "https://gmmdistributors.xyz/"
TEXT_EXT = {".html", ".xml", ".txt", ".css", ".js", ".json", ".webmanifest"}
SKIP_NAMES = {"_redirects", ".git", ".DS_Store", "CNAME", ".github"}
BIG_IMAGE_BYTES = 450_000
MAX_SIDE = 1600

NOT_FOUND = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="robots" content="noindex">
<title>Page not found · GMM Distributors</title>
<style>
  body{font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;margin:0;min-height:100vh;display:flex;
       align-items:center;justify-content:center;background:#f6f3ea;color:#14201a;text-align:center;padding:24px}
  a{display:inline-block;margin-top:16px;padding:12px 22px;border-radius:999px;background:#1f6b3a;color:#fff;
    text-decoration:none;font-weight:600}
</style>
</head>
<body>
<div>
  <h1>Page not found</h1>
  <p>এই পাতাটি পাওয়া যায়নি। · This page does not exist.</p>
  <a id="home" href="index.html">GMM Distributors home</a>
</div>
<script>
  // github.io/<repo>/ (project site) or a custom domain (root): find the site's home either way.
  var p = location.pathname.split('/').filter(Boolean);
  var base = location.hostname.endsWith('github.io') && p.length ? '/' + p[0] + '/' : '/';
  document.getElementById('home').href = base;
</script>
</body>
</html>
"""


def fix_text(name: str, text: str, site_url: str) -> str:
    if name.endswith(".html"):
        # Home-page links: "/" (and "/#section") only work at a domain root.
        text = re.sub(r'(href=["\'])/(#[^"\']*)?(["\'])', lambda m: f"{m.group(1)}index.html{m.group(2) or ''}{m.group(3)}", text)
        # Any other root-relative local link ("/products.html") -> relative
        text = re.sub(r'((?:href|src)=["\'])/(?!/)([^"\']+)', r"\1\2", text)
    if site_url != DOMAIN:
        text = text.replace(DOMAIN, site_url)
        # URL-encoded copies inside share links (wa.me?text=…, mailto:…&body=…)
        text = text.replace("https%3A%2F%2Fgmmdistributors.xyz%2F", site_url.replace(":", "%3A").replace("/", "%2F"))
        text = text.replace("https%3A//gmmdistributors.xyz/", site_url.replace(":", "%3A"))  # vCard (Save contact) link
    return text


def shrink_image(src: Path, dst: Path) -> bool:
    """Resize a big JPEG/PNG in place of the copy (same name and format). Returns False if Pillow is missing."""
    try:
        from PIL import Image, ImageOps
    except ImportError:
        return False
    with Image.open(src) as im:
        im = ImageOps.exif_transpose(im)
        im.thumbnail((MAX_SIDE, MAX_SIDE))
        fmt = (im.format or src.suffix.lstrip(".")).upper()
        if src.suffix.lower() in (".jpg", ".jpeg"):
            im.convert("RGB").save(dst, "JPEG", quality=82, optimize=True, progressive=True)
        elif src.suffix.lower() == ".png":
            im.save(dst, "PNG", optimize=True)
        elif src.suffix.lower() == ".webp":
            im.save(dst, "WEBP", quality=80, method=6)
        else:
            return False
    if dst.stat().st_size >= src.stat().st_size:  # no gain: keep the original bytes
        shutil.copy2(src, dst)
    return True


def referenced(src: Path) -> str:
    """All text of the site, to see which images are really used."""
    return "\n".join(p.read_text(encoding="utf-8", errors="ignore") for p in src.rglob("*")
                     if p.is_file() and p.suffix in TEXT_EXT and ".git" not in p.parts)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("src", help="website folder (gmm-distributors-website)")
    ap.add_argument("out", help="output folder, normally docs")
    ap.add_argument("--site-url", default=DOMAIN, help=f"address search engines and share buttons use (default {DOMAIN})")
    ap.add_argument("--keep-images", action="store_true", help="copy images unchanged (no resizing, keep unused backups)")
    a = ap.parse_args()

    src, out = Path(a.src).resolve(), Path(a.out).resolve()
    site_url = a.site_url if a.site_url.endswith("/") else a.site_url + "/"
    if not (src / "index.html").exists():
        sys.exit(f"{src} has no index.html: give the website folder")
    if out == src or src in out.parents:
        sys.exit("output must be outside the website folder")
    # Only clear a folder this script made (or an empty one) - never someone's other docs.
    if out.exists() and any(out.iterdir()) and not (out / ".nojekyll").exists():
        sys.exit(f"{out} has files that this script did not create. Move them out first (e.g. to design/).")
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True)

    all_text = referenced(src)
    copied = skipped = shrunk = 0
    before = after = 0
    for p in sorted(src.rglob("*")):
        rel = p.relative_to(src)
        if any(part in SKIP_NAMES for part in rel.parts) or p.is_dir():
            continue
        dst = out / rel
        dst.parent.mkdir(parents=True, exist_ok=True)
        if p.suffix in TEXT_EXT:
            dst.write_text(fix_text(p.name, p.read_text(encoding="utf-8"), site_url), encoding="utf-8")
        elif p.suffix.lower() in (".jpg", ".jpeg", ".png", ".webp") and not a.keep_images:
            if rel.as_posix() not in all_text and p.name not in all_text:
                skipped += 1  # backup / unused picture
                continue
            before += p.stat().st_size
            if p.stat().st_size > BIG_IMAGE_BYTES and shrink_image(p, dst):
                shrunk += 1
            else:
                shutil.copy2(p, dst)
            after += dst.stat().st_size
        else:
            shutil.copy2(p, dst)
        copied += 1

    (out / ".nojekyll").write_text("", encoding="utf-8")  # serve files as they are (no Jekyll processing)
    if not (out / "404.html").exists():
        (out / "404.html").write_text(NOT_FOUND, encoding="utf-8")

    # Check: every local link and image in the copy exists.
    missing = []
    for page in out.rglob("*.html"):
        for ref in re.findall(r'(?:href|src)=["\']([^"\'#?]+)', page.read_text(encoding="utf-8")):
            if re.match(r"^[a-z][a-z0-9+.-]*:|^//", ref, re.I) or "${" in ref or "{{" in ref:
                continue
            if not (page.parent / ref).resolve().exists():
                missing.append(f"{page.relative_to(out)} -> {ref}")
    print(f"Wrote {out}: {copied} files ({shrunk} large photos resized, {skipped} unused images left out)")
    if before:
        print(f"Images: {before / 1e6:.1f} MB -> {after / 1e6:.1f} MB")
    print(f"Canonical / share address: {site_url}")
    if missing:
        print("Broken local links (also broken on the live site):", *sorted(set(missing)), sep="\n  - ")


if __name__ == "__main__":
    main()
