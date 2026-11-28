package com.gmmdistributors.app.catalog

import com.gmmdistributors.app.api.Category
import com.gmmdistributors.app.api.CropDose
import com.gmmdistributors.app.api.Product
import com.gmmdistributors.app.api.ProductVariant
import org.json.JSONObject
import java.security.MessageDigest

/**
 * "Catalog pack" = the whole product catalogue as plain files that need no backend to read:
 *
 *   manifest.json     {"format":1, "seq":1764230400, "generated_at":"…", "min_app_version":1,
 *                      "files":{"products.csv":{"sha256":"…"}, "categories.csv":{…}, "crop_doses.csv":{…}}}
 *   categories.csv    slug,name,name_bn,kind,sort_order[,id]
 *   products.csv      one row per pack (variant); product columns repeat on every row of that product
 *   crop_doses.csv    optional: product_slug,crop_name,crop_name_bn,dose_min,dose_max,unit,label_note,label_note_bn
 *   images/…          optional product photos referenced from products.csv "image" column
 *
 * The same pack is bundled in the APK (assets/catalog/), published to a static host (CDN / GitHub Pages /
 * Django media folder) and produced by scripts/catalog_pack.py, so every copy is read by this one parser.
 *
 * Rule: a pack is accepted whole or not at all. One bad row rejects the update and the phone keeps
 * its last good catalogue. A typo in a spreadsheet must never empty the shop on 10,000 phones.
 */
object CatalogPack {

    const val FORMAT = 1
    const val MAX_FILE_BYTES = 1_000_000
    private const val MAX_PRODUCTS = 200
    private const val MAX_VARIANTS = 600
    val FILES_REQUIRED = listOf("categories.csv", "products.csv")
    val FILES_OPTIONAL = listOf("crop_doses.csv")

    private val KINDS = setOf("fertilizer", "pesticide", "food", "ayush")
    private val DOSE_UNITS = setOf("KG_ACRE", "ML_LITRE", "L_ACRE", "G_TREE")
    /** Same choices as ProductVariant.GST_RATES on the server, so an order never fails on a tax rate. */
    private val GST_RATES = setOf(0.0, 5.0, 12.0, 18.0)

    /** Columns products.csv must have. Anything else (extra notes columns etc.) is ignored. */
    val PRODUCT_COLUMNS_REQUIRED = listOf(
        "variant_id", "sku", "product_id", "product_slug", "category_slug", "name", "pack_label", "price", "stock",
    )

    data class FileInfo(val sha256: String)

    data class Manifest(
        val format: Int,
        /** Monotonic catalogue sequence (Unix seconds of the last catalogue change). Higher always wins. */
        val seq: Long,
        val generatedAt: String,
        val minAppVersion: Int,
        val files: Map<String, FileInfo>,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("format", format).put("seq", seq).put("generated_at", generatedAt).put("min_app_version", minAppVersion)
            .put("files", JSONObject().apply { files.forEach { (k, v) -> put(k, JSONObject().put("sha256", v.sha256)) } })

        companion object {
            fun parse(text: String): Manifest {
                val j = JSONObject(text.removePrefix("\uFEFF"))
                val files = LinkedHashMap<String, FileInfo>()
                j.optJSONObject("files")?.let { f -> f.keys().forEach { k -> files[k] = FileInfo(f.optJSONObject(k)?.optString("sha256").orEmpty().lowercase()) } }
                return Manifest(
                    format = j.optInt("format", 0),
                    seq = j.optLong("seq", 0L),
                    generatedAt = j.optString("generated_at"),
                    minAppVersion = j.optInt("min_app_version", 1),
                    files = files,
                )
            }
        }
    }

    /** Parsed, validated catalogue lane (the part of the catalogue a pack owns). */
    data class Parsed(
        val manifest: Manifest,
        val categories: List<Category>,
        val products: List<Product>,
    )

    /** [integrity] = files did not match their checksums (half-uploaded / interrupted): retry later, do not blacklist. */
    class PackError(val problems: List<String>, val integrity: Boolean = false) : Exception(problems.take(5).joinToString("; "))

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * @param files       file name -> raw bytes (exactly what was downloaded / read from assets)
     * @param resolveImage turns a relative "image" value (e.g. images/neem.webp) into a loadable URL
     * @param appVersion  this app's versionCode (packs may require a newer app for new columns)
     */
    fun parse(
        manifest: Manifest,
        files: Map<String, ByteArray>,
        appVersion: Int,
        resolveImage: (String) -> String,
    ): Parsed {
        val problems = ArrayList<String>()
        if (manifest.format != FORMAT) throw PackError(listOf("Unsupported pack format ${manifest.format} (this app reads format $FORMAT)."))
        if (manifest.seq <= 0L) problems.add("manifest.json: seq must be a positive number.")
        if (manifest.minAppVersion > appVersion) throw PackError(listOf("Pack needs app version ${manifest.minAppVersion} (this is $appVersion)."))
        for (name in FILES_REQUIRED + FILES_OPTIONAL) {
            val bytes = files[name]
            val info = manifest.files[name]
            if (bytes == null) { if (name in FILES_REQUIRED) problems.add("$name is missing."); continue }
            if (bytes.size > MAX_FILE_BYTES) problems.add("$name is larger than ${MAX_FILE_BYTES / 1000} KB.")
            if (info == null) problems.add("manifest.json does not list $name.")
            else if (info.sha256 != sha256(bytes)) problems.add("$name does not match its checksum (incomplete download or edited after build).")
        }
        if (problems.isNotEmpty()) throw PackError(problems, integrity = problems.all { "checksum" in it })

        fun table(name: String): Csv.Table? = files[name]?.let {
            try { Csv.parse(String(it, Charsets.UTF_8)) } catch (e: Csv.CsvError) { problems.add("$name: ${e.message}"); null }
        }

        val categories = table("categories.csv")?.let { readCategories(it, problems) } ?: emptyList()
        val doses = table("crop_doses.csv")?.let { readDoses(it, problems) } ?: emptyMap()
        val products = table("products.csv")?.let { readProducts(it, categories, doses, resolveImage, problems) } ?: emptyList()
        if (problems.isEmpty() && products.isEmpty()) problems.add("products.csv has no products.")
        if (problems.isNotEmpty()) throw PackError(problems)
        // Only categories that have at least one product, like the server does.
        val used = products.map { it.categorySlug }.toSet()
        return Parsed(manifest, categories.filter { it.slug in used }.sortedBy { it.sortOrder }, products)
    }

    // ---------- categories.csv ----------

    private fun readCategories(t: Csv.Table, problems: MutableList<String>): List<Category> {
        listOf("slug", "name", "kind").filterNot { t.has(it) }.forEach { problems.add("categories.csv: column \"$it\" is missing.") }
        if (problems.isNotEmpty()) return emptyList()
        val out = ArrayList<Category>()
        val seen = HashSet<String>()
        t.rows.forEachIndexed { i, r ->
            val at = "categories.csv line ${t.lineOf(i)}"
            val slug = r["slug"].orEmpty()
            if (!SLUG.matches(slug)) { problems.add("$at: slug \"$slug\" must be lower-case letters, numbers and dashes."); return@forEachIndexed }
            if (!seen.add(slug)) problems.add("$at: category \"$slug\" is listed twice.")
            val kind = r["kind"].orEmpty().lowercase()
            if (kind !in KINDS) problems.add("$at: kind \"$kind\" must be one of ${KINDS.joinToString()}.")
            if (r["name"].isNullOrBlank()) problems.add("$at: name is empty.")
            out.add(Category(
                id = r["id"]?.toIntOrNull() ?: (i + 1),
                slug = slug, name = r["name"].orEmpty(), nameBn = r["name_bn"].orEmpty(),
                sortOrder = r["sort_order"]?.toIntOrNull() ?: (i + 1), kind = kind,
            ))
        }
        return out
    }

    // ---------- crop_doses.csv ----------

    private fun readDoses(t: Csv.Table, problems: MutableList<String>): Map<String, List<CropDose>> {
        listOf("product_slug", "crop_name", "dose_min", "unit").filterNot { t.has(it) }.forEach { problems.add("crop_doses.csv: column \"$it\" is missing.") }
        if (problems.isNotEmpty()) return emptyMap()
        val out = LinkedHashMap<String, MutableList<CropDose>>()
        t.rows.forEachIndexed { i, r ->
            val at = "crop_doses.csv line ${t.lineOf(i)}"
            val min = num(r["dose_min"])
            val max = r["dose_max"].orEmpty().let { if (it.isBlank()) null else num(it) }
            val unit = r["unit"].orEmpty().uppercase()
            when {
                min == null || min <= 0 -> problems.add("$at: dose_min must be a number above 0.")
                r["dose_max"].orEmpty().isNotBlank() && (max == null || max < min) -> problems.add("$at: dose_max must be empty or at least dose_min.")
                unit !in DOSE_UNITS -> problems.add("$at: unit must be one of ${DOSE_UNITS.joinToString()}.")
                else -> out.getOrPut(r["product_slug"].orEmpty()) { ArrayList() }.add(CropDose(
                    cropName = r["crop_name"].orEmpty(), cropNameBn = r["crop_name_bn"].orEmpty(),
                    doseMin = min, doseMax = max, unit = unit,
                    labelNote = r["label_note"].orEmpty(), labelNoteBn = r["label_note_bn"].orEmpty(),
                ))
            }
        }
        return out
    }

    // ---------- products.csv ----------

    /** Product-level columns: every row of a product must agree (blank = "same as above"). */
    private val PRODUCT_FIELDS = listOf(
        "product_id", "category_slug", "kind", "name", "name_bn", "short_description", "short_description_bn",
        "description", "description_bn", "composition", "composition_bn", "benefits", "benefits_bn",
        "caution", "caution_bn", "license_no", "drawable", "image", "is_featured", "product_sort_order",
    )

    private fun readProducts(
        t: Csv.Table,
        categories: List<Category>,
        doses: Map<String, List<CropDose>>,
        resolveImage: (String) -> String,
        problems: MutableList<String>,
    ): List<Product> {
        PRODUCT_COLUMNS_REQUIRED.filterNot { t.has(it) }.forEach { problems.add("products.csv: column \"$it\" is missing.") }
        if (problems.isNotEmpty()) return emptyList()
        if (t.rows.size > MAX_VARIANTS) { problems.add("products.csv has more than $MAX_VARIANTS rows."); return emptyList() }
        val catBySlug = categories.associateBy { it.slug }

        // Group rows by product, keeping the sheet's order (it is the display order unless sort columns say otherwise).
        val groups = LinkedHashMap<String, MutableList<Int>>()
        t.rows.forEachIndexed { i, r -> groups.getOrPut(r["product_slug"].orEmpty()) { ArrayList() }.add(i) }
        if (groups.size > MAX_PRODUCTS) { problems.add("products.csv has more than $MAX_PRODUCTS products."); return emptyList() }

        val variantIds = HashMap<Int, Int>()
        val skus = HashMap<String, Int>()
        val productIds = HashMap<Int, String>()
        val out = ArrayList<Product>()

        for ((pIndex, entry) in groups.entries.withIndex()) {
            val (slug, rowIdx) = entry
            val first = t.lineOf(rowIdx.first())
            if (!SLUG.matches(slug)) { problems.add("products.csv line $first: product_slug \"$slug\" must be lower-case letters, numbers and dashes."); continue }

            // Merge product-level fields across the product's rows.
            val f = HashMap<String, String>()
            for (i in rowIdx) for (col in PRODUCT_FIELDS) {
                val v = t.rows[i][col].orEmpty()
                if (v.isBlank()) continue
                val prev = f[col]
                if (prev == null) f[col] = v
                else if (prev != v) problems.add("products.csv line ${t.lineOf(i)}: \"$col\" differs from the first row of $slug. Keep product details the same on every pack row (or leave them blank).")
            }
            val at = "products.csv ($slug, line $first)"
            val pid = f["product_id"]?.toIntOrNull()
            if (pid == null || pid <= 0) problems.add("$at: product_id must be a whole number (the product's id on the GMM server).")
            else productIds.put(pid, slug)?.let { other -> if (other != slug) problems.add("$at: product_id $pid is also used by $other.") }
            val cat = catBySlug[f["category_slug"].orEmpty()]
            if (cat == null) problems.add("$at: category_slug \"${f["category_slug"].orEmpty()}\" is not in categories.csv.")
            val kind = f["kind"]?.lowercase() ?: cat?.kind ?: "fertilizer"
            if (kind !in KINDS) problems.add("$at: kind \"$kind\" must be one of ${KINDS.joinToString()}.")
            if (f["name"].isNullOrBlank()) problems.add("$at: name is empty.")
            val image = f["image"].orEmpty()
            val imageUrl = when {
                image.isBlank() -> ""
                image.startsWith("https://") || image.startsWith("http://") -> image
                image.contains("..") || image.startsWith("/") -> { problems.add("$at: image \"$image\" must be a web link or a file inside the pack (images/…)."); "" }
                else -> resolveImage(image)
            }
            val drawable = f["drawable"].orEmpty()
            if (drawable.isNotBlank() && !DRAWABLE.matches(drawable)) problems.add("$at: drawable \"$drawable\" is not a valid picture name.")

            val variants = ArrayList<ProductVariant>()
            for (i in rowIdx) {
                val r = t.rows[i]
                val vat = "products.csv line ${t.lineOf(i)}"
                val vid = r["variant_id"]?.toIntOrNull()
                val price = num(r["price"])
                val mrp = r["mrp"].orEmpty().let { if (it.isBlank()) null else num(it) }
                val stock = r["stock"]?.toIntOrNull()
                val gst = r["gst_rate"].orEmpty().let { if (it.isBlank()) 5.0 else num(it) }
                val weight = r["weight_kg"].orEmpty().let { if (it.isBlank()) 0.0 else num(it) }
                val sku = r["sku"].orEmpty()
                val active = bool(r["is_active"], default = true)
                when {
                    vid == null || vid <= 0 -> problems.add("$vat: variant_id must be a whole number (the pack's id on the GMM server).")
                    variantIds.put(vid, t.lineOf(i)) != null -> problems.add("$vat: variant_id $vid is used twice.")
                }
                if (sku.isBlank()) problems.add("$vat: sku is empty.")
                else skus.put(sku.uppercase(), t.lineOf(i))?.let { problems.add("$vat: sku $sku is used twice (also line $it).") }
                if (r["pack_label"].isNullOrBlank()) problems.add("$vat: pack_label is empty (e.g. 1 kg Pack).")
                if (price == null || price <= 0.0) problems.add("$vat: price must be a number above 0 (no ₹ sign or commas).")
                if (r["mrp"].orEmpty().isNotBlank() && (mrp == null || (price != null && mrp < price))) problems.add("$vat: mrp must be empty or at least the price.")
                if (stock == null || stock < 0) problems.add("$vat: stock must be a whole number, 0 or more.")
                if (gst == null || gst !in GST_RATES) problems.add("$vat: gst_rate must be one of 0, 5, 12, 18.")
                if (weight == null || weight < 0) problems.add("$vat: weight_kg must be a number (0 if unknown).")
                if (vid != null && price != null && stock != null && gst != null && weight != null) {
                    variants.add(ProductVariant(
                        id = vid, productId = pid ?: 0, label = r["pack_label"].orEmpty(), labelBn = r["pack_label_bn"].orEmpty(),
                        sku = sku, weightKg = weight, price = price, gstRate = gst, hsnCode = r["hsn_code"].orEmpty(),
                        stock = stock, isActive = active, mrp = mrp?.takeIf { it > price },
                    ))
                }
            }
            val live = variants.filter { it.isActive }
            if (live.isEmpty()) continue  // product switched off: every pack is_active = 0 (same rule as the server)
            out.add(Product(
                id = pid ?: 0, slug = slug, categorySlug = cat?.slug ?: f["category_slug"].orEmpty(), kind = kind,
                name = f["name"].orEmpty(), nameBn = f["name_bn"].orEmpty(),
                shortDescription = f["short_description"].orEmpty(), shortDescriptionBn = f["short_description_bn"].orEmpty(),
                description = f["description"].orEmpty(), descriptionBn = f["description_bn"].orEmpty(),
                composition = f["composition"].orEmpty(), compositionBn = f["composition_bn"].orEmpty(),
                licenseNo = f["license_no"].orEmpty(), caution = f["caution"].orEmpty(), cautionBn = f["caution_bn"].orEmpty(),
                benefits = lines(f["benefits"]), benefitsBn = lines(f["benefits_bn"]),
                drawableName = drawable, imageUrl = imageUrl,
                isFeatured = bool(f["is_featured"], default = false),
                sortOrder = f["product_sort_order"]?.toIntOrNull() ?: (pIndex + 1),
                variants = live, cropDoses = doses[slug].orEmpty(),
            ))
        }
        val unknownDoseSlugs = doses.keys - groups.keys
        unknownDoseSlugs.forEach { problems.add("crop_doses.csv: product_slug \"$it\" is not in products.csv.") }
        return out.sortedWith(compareBy<Product> { it.sortOrder }.thenBy { it.name })
    }

    private val SLUG = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")
    private val DRAWABLE = Regex("^[a-z][a-z0-9_]{0,59}$")

    /** "1,150.00", "₹ 250" and " 250 " are all read as numbers (spreadsheets love formatting). */
    private fun num(v: String?): Double? = v?.replace("₹", "")?.replace(",", "")?.trim()?.toDoubleOrNull()?.takeIf { !it.isNaN() && !it.isInfinite() }

    private fun bool(v: String?, default: Boolean): Boolean = when (v?.trim()?.lowercase()) {
        null, "" -> default
        "1", "true", "yes", "y", "on", "হ্যাঁ" -> true
        else -> false
    }

    /** Benefits are written in one cell, separated by "|" (one cell = one product, easy in Excel). */
    private fun lines(v: String?): List<String> = v.orEmpty().split('|', '\n').map { it.trim() }.filter { it.isNotEmpty() }
}
