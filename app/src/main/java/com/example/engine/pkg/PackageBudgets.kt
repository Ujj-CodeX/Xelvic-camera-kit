package com.example.engine.pkg

import com.example.engine.render.RenderGraphContract
import com.example.engine.scene.CompiledBudgets
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Category 9 Phase 2 (P2.1): the typed `budgets` contract — parser, nested allow-list, range check.
 *
 * `budgets` is an **optional, typed object** carried by a manifest. It is the package author's own
 * promise about the package's content, and every key is independently optional so an author can
 * declare one ceiling without implying anything about the rest.
 *
 * ### What this object does, and what it deliberately does not
 *
 * P2.1 lands the contract only. This object decides whether a *declaration* is usable — is it the
 * right type, is it in range, is the key one the engine knows, does the package ask for more than
 * the engine can honour. It never measures content: no directory walk, no triangle count, no image
 * dimension read, no comparison of a declared ceiling against what the package actually contains.
 * All of that is P2.2, which is why a well-formed declaration cannot change whether a package is
 * accepted today.
 *
 * ### Two axes, kept independent
 *
 * - **Declaration wellformedness** (this object, today): a value out of its type or range, a value
 *   above the corresponding engine cap, or an unknown nested key is an **error** for `xfilter/3` —
 *   a pure manifest defect with no content risk. An unknown nested key on a legacy schema is a
 *   **warning** and is ignored, mirroring the top-level field policy.
 * - **Cap maturity** (P2.2): content exceeding an engine cap is judged against the cap's track
 *   record, whether or not anything was declared. A declaration can only ever *add* a failure; it
 *   can never suppress the ceiling, so declaring nothing is never safer than declaring correctly.
 *
 * ### Bounds are named, never re-declared
 *
 * Every upper bound below points at the engine constant that enforces it, and says so in the
 * diagnostic. That is the whole reason the bounds are not written as bare numbers here: the contract
 * and the cap cannot drift apart if there is only one of each.
 */
object PackageBudgets {

    /** Stable prefix on every budget diagnostic. Codes are `budget.<key>` or `budget.<issue>`. */
    const val CODE_PREFIX = "budget."

    /**
     * The **content-budget default**: the byte ceiling applied to a package that declares no
     * `maxPackageBytes`.
     *
     * This is not the archive-safety guard. The two are different quantities with different owners,
     * different measurements and different failure paths, and they must not be aligned to each
     * other:
     *
     * | | this default | the guard ([PackageValidator.MAX_PACKAGE_BYTES]) |
     * |---|---|---|
     * | measures | the whole package **directory** | the **uncompressed stream** of an untrusted archive |
     * | applies to | packages that declare nothing | every archive, before any parsing |
     * | owner | the authoring contract | host-process protection |
     * | author may change it | yes, by declaring `maxPackageBytes` | no |
     * | on breach | a budget failure | install refused, temp directory deleted |
     *
     * Lowering the guard to this value would reject legitimate large imports and conflate "how much
     * may an untrusted archive write" with "how big should a Lens be".
     */
    const val DEFAULT_MAX_PACKAGE_BYTES: Long = 8L * 1024 * 1024

    private const val SCHEMA_XFILTER3 = "xfilter/3"
    private const val SCHEMA_XFILTER4 = "xfilter/4"

    /**
     * Outcome of checking a manifest's `budgets` declaration.
     *
     * [warnings] carries declaration warnings that do **not** reject the package — today, an unknown
     * nested key on a legacy schema. It is only meaningful alongside a valid declaration.
     */
    data class Resolution(
        val budgets: CompiledBudgets,
        val errorReason: String? = null,
        val warnings: List<String> = emptyList()
    ) {
        val isValid: Boolean get() = errorReason == null
    }

    private enum class Kind { INT, LONG, FLOAT }

    /** One typed key: the accepted JSON type, the accepted range, and the cap that supplies the max. */
    private class KeySpec(
        val key: String,
        val kind: Kind,
        val minValue: Double,
        /** `true` for a strictly-greater-than minimum (`> 0`), `false` for `>= minValue`. */
        val exclusiveMin: Boolean,
        /** Inclusive upper bound, or `null` when Phase 2 defines none for this key yet. */
        val maxValue: Double?,
        /** Names the constant behind [maxValue], for the diagnostic. Empty when there is no bound. */
        val maxLabel: String
    )

    private val SPECS: List<KeySpec> = listOf(
        KeySpec(
            CompiledBudgets.KEY_MAX_NODES, Kind.INT, 1.0, false,
            PackageValidator.MAX_NODES.toDouble(),
            "the engine node cap (PackageValidator.MAX_NODES = ${PackageValidator.MAX_NODES})"
        ),
        KeySpec(
            CompiledBudgets.KEY_MAX_BEHAVIORS, Kind.INT, 1.0, false,
            PackageValidator.MAX_BEHAVIORS.toDouble(),
            "the engine behavior cap (PackageValidator.MAX_BEHAVIORS = ${PackageValidator.MAX_BEHAVIORS})"
        ),
        // An author may declare any payload up to the archive guard, but never past it: the guard is
        // unconditional and a budget cannot talk the engine out of it.
        KeySpec(
            CompiledBudgets.KEY_MAX_PACKAGE_BYTES, Kind.LONG, 1.0, false,
            PackageValidator.MAX_PACKAGE_BYTES.toDouble(),
            "the archive-safety guard (PackageValidator.MAX_PACKAGE_BYTES = ${PackageValidator.MAX_PACKAGE_BYTES})"
        ),
        KeySpec(
            CompiledBudgets.KEY_MAX_TEXTURE_DIM, Kind.INT, 1.0, false,
            PackageValidator.MAX_TEXTURE_DIMENSION.toDouble(),
            "the engine texture-dimension cap (PackageValidator.MAX_TEXTURE_DIMENSION = ${PackageValidator.MAX_TEXTURE_DIMENSION})"
        ),
        // Triangle ceilings. The cap values are the reference figures the audit cites (P29), not
        // numbers chosen here.
        KeySpec(
            CompiledBudgets.KEY_MAX_TRIANGLES, Kind.INT, 0.0, false,
            PackageValidator.MAX_TRIANGLES.toDouble(),
            "the engine triangle cap (PackageValidator.MAX_TRIANGLES = ${PackageValidator.MAX_TRIANGLES})"
        ),
        KeySpec(
            CompiledBudgets.KEY_MAX_SKINNED_TRIANGLES, Kind.INT, 0.0, false,
            PackageValidator.MAX_SKINNED_TRIANGLES.toDouble(),
            "the engine skinned-triangle cap " +
                "(PackageValidator.MAX_SKINNED_TRIANGLES = ${PackageValidator.MAX_SKINNED_TRIANGLES})"
        ),
        // Draw calls stay unbounded above, deliberately. No source gives an engine draw-call ceiling,
        // the count is derived rather than exact (visibility and face instancing are not knowable at
        // install), and the plan makes any draw-call finding advisory. A bound invented here would
        // reject a declaration for exceeding a limit nothing enforces.
        KeySpec(CompiledBudgets.KEY_MAX_DRAW_CALLS, Kind.INT, 0.0, false, null, ""),
        KeySpec(
            CompiledBudgets.KEY_MAX_TARGETS, Kind.INT, 1.0, false,
            RenderGraphContract.MAX_RENDER_TARGETS.toDouble(),
            "the engine render-target cap (RenderGraphContract.MAX_RENDER_TARGETS = ${RenderGraphContract.MAX_RENDER_TARGETS})"
        ),
        // Expressed through the engine's render-target model at its reference viewport — not total
        // engine GPU memory, which no complete accounting covers and which is therefore not
        // declarable.
        KeySpec(
            CompiledBudgets.KEY_MAX_RENDER_TARGET_BYTES, Kind.LONG, 0.0, false,
            RenderGraphContract.MAX_RT_BYTES_1080P.toDouble(),
            "the engine render-target ceiling at the reference viewport " +
                "(RenderGraphContract.MAX_RT_BYTES_1080P = ${RenderGraphContract.MAX_RT_BYTES_1080P})"
        ),
        // Frame-time and activation-time targets are policy, not caps: a lower bound of "positive" is
        // all that is checkable here. The frame bound that keeps the quality ladder sound is a
        // runtime concern (P2.4); the activation target is declared-only.
        KeySpec(CompiledBudgets.KEY_MAX_FRAME_MS_P95, Kind.FLOAT, 0.0, true, null, ""),
        KeySpec(CompiledBudgets.KEY_MAX_ACTIVATION_MS, Kind.FLOAT, 0.0, true, null, "")
    )

    /**
     * Fully checks a manifest's `budgets` declaration against [schema].
     *
     * Reports at most one defect: unknown nested keys are reported before value defects, and value
     * defects are reported in the canonical key order rather than in manifest order, so the message
     * for a given manifest does not depend on how its keys happened to be written.
     */
    fun resolve(manifestJson: JSONObject, schema: String): Resolution {
        val core = read(manifestJson)

        val firstUnknown = core.unknownKeys.firstOrNull()
        if (firstUnknown != null && (schema == SCHEMA_XFILTER3 || schema == SCHEMA_XFILTER4)) {
            return Resolution(
                CompiledBudgets.DEFAULT,
                "${CODE_PREFIX}unknownKey: unknown budgets key '$firstUnknown' in $schema manifest (fails closed)"
            )
        }
        core.defects.firstOrNull()?.let { return Resolution(CompiledBudgets.DEFAULT, it) }

        val warnings = core.unknownKeys.map {
            "${CODE_PREFIX}unknownKey: ignoring unknown budgets key '$it' on legacy schema '$schema'"
        }
        return Resolution(core.budgets, null, warnings)
    }

    /**
     * Typed read for the compiler. Never fails: unknown keys are ignored and malformed values are
     * dropped, because [resolve] has already been the gate.
     *
     * `Compiler` runs on paths that do not validate first, and a budget is a declaration, not an
     * instruction — so a manifest that reaches compilation must always yield a usable value rather
     * than an exception, and a dropped key must read as undeclared rather than as zero.
     */
    fun parse(manifestJson: JSONObject): CompiledBudgets = read(manifestJson).budgets

    /**
     * The byte ceiling that applies to a package: its own declaration, or the content-budget default
     * when it declared none. Undeclared and declared stay distinguishable in [CompiledBudgets]; this
     * is where the default is applied, at the point of use.
     */
    fun effectiveMaxPackageBytes(budgets: CompiledBudgets): Long =
        budgets.maxPackageBytes ?: DEFAULT_MAX_PACKAGE_BYTES

    // ---------------------------------------------------------------------------------------------
    // Content enforcement (P2.2)
    // ---------------------------------------------------------------------------------------------

    /**
     * Checks a package's **content** against its declaration and against the engine caps that bear
     * on content. This is the half of the contract that needs the files on disk, so it is separate
     * from [resolve], which needs only the manifest.
     *
     * Two independent judgements, composed as the plan requires:
     *
     * | Situation | Outcome |
     * |---|---|
     * | Author declared a ceiling and content exceeds it | **ERROR** — the author's own promise is broken |
     * | Content exceeds a **new** engine cap (`MAX_TEXTURE_DIMENSION` wiring, `MAX_TRIANGLES`, `MAX_SKINNED_TRIANGLES`, the 8 MB payload default) | **WARNING** — first release, corpus-unverified |
     * | Content exceeds an **established** cap (`MAX_NODES`, `MAX_BEHAVIORS`, `MAX_RENDER_TARGETS`, 128 MB RT) | **ERROR**, enforced in `PackageValidator` where the manifest alone decides it |
     *
     * A declaration can only ever *add* a failure. Declaring nothing is never safer than declaring
     * correctly, and content is judged against the caps whether or not anything was declared.
     *
     * ### What is measured, and how
     *
     * - **Package bytes**: every regular file under the package root, each physical file once by
     *   canonical path. Not `assets[].bytes`: two shipped legacy packages carry 51 % and 84 % of
     *   their directory as undeclared authoring artefacts, and a declared-size sum would let those
     *   ship unmeasured.
     * - **Texture dimensions**: the intrinsic header of each declared image asset, not the uploaded
     *   (possibly downsampled) texture.
     * - **Triangles**: distinct mesh assets by canonical path, so three LODs count as three assets
     *   (they are all resident) while one asset shared by eight nodes counts once.
     *
     * A missing package directory or a missing asset is **not** this function's failure to report:
     * asset presence, hashes and GLB structure are validated elsewhere, and reporting them twice
     * would replace a specific error with a vaguer one.
     */
    fun validateContent(
        manifestJson: JSONObject,
        packageDir: File
    ): PackageValidator.ValidationResult {
        // A manifest defect, not a content one — reported here as well as in `validateManifest`
        // because the bundled directory path skips `validateManifest` entirely, and two assets
        // sharing an id silently keep only the last one at compile time.
        PackageValidator.assetIdDuplicateError(manifestJson)?.let {
            return PackageValidator.ValidationResult.fail(it)
        }

        val budgets = parse(manifestJson)
        val warnings = ArrayList<String>()

        if (packageDir.isDirectory) {
            val bytes = directoryBytes(packageDir)
            val declared = budgets.maxPackageBytes
            if (declared != null) {
                if (bytes > declared) {
                    return PackageValidator.ValidationResult.fail(
                        "${CODE_PREFIX}maxPackageBytes: package directory is $bytes bytes " +
                            "(limit $declared)"
                    )
                }
            } else if (bytes > DEFAULT_MAX_PACKAGE_BYTES) {
                warnings += "${CODE_PREFIX}maxPackageBytes: package directory is $bytes bytes, above " +
                    "the content-budget default of $DEFAULT_MAX_PACKAGE_BYTES — declare " +
                    "maxPackageBytes or reduce the package"
            }
        }

        var triangles = 0L
        var skinnedTriangles = 0L
        // Per-tier reporting below needs triangles keyed by file and a node's asset → its path.
        val trianglesByPath = HashMap<String, Long>()
        val assetPathById = HashMap<String, String>()
        val imageAssets = ArrayList<Pair<String, File>>()
        val assets = manifestJson.optJSONArray("assets")
        if (assets != null && packageDir.isDirectory) {
            val counted = HashSet<String>()
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val path = asset.optString("path", asset.optString("uri", ""))
                if (path.isEmpty()) continue
                val assetId = asset.optString("id", "")
                if (assetId.isNotEmpty()) assetPathById[assetId] = path
                val file = File(packageDir, path)
                if (!file.isFile) continue
                // One physical file, one measurement — duplicate paths are legal and common. A
                // second *asset entry* pointing at the same file still needs its own path key for
                // the per-tier report below, so only the totals are deduped.
                val canonical = try {
                    file.canonicalPath
                } catch (_: Exception) {
                    file.absolutePath
                }
                val firstSighting = counted.add(canonical)

                when (file.extension.lowercase()) {
                    "png", "jpg", "jpeg", "astc", "webp" -> {
                        if (!firstSighting) continue
                        imageAssets += path.replace('\\', '/') to file
                        val dims = ImageDimensions.read(file) ?: continue
                        val longest = maxOf(dims.first, dims.second)
                        val declaredDim = budgets.maxTextureDim
                        if (declaredDim != null && longest > declaredDim) {
                            return PackageValidator.ValidationResult.fail(
                                "${CODE_PREFIX}maxTextureDim: '${file.name}' is " +
                                    "${dims.first}x${dims.second} (longest edge $longest, limit $declaredDim)"
                            )
                        }
                        if (longest > PackageValidator.MAX_TEXTURE_DIMENSION) {
                            warnings += "${CODE_PREFIX}maxTextureDim: '${file.name}' is " +
                                "${dims.first}x${dims.second}, above the engine cap of " +
                                "${PackageValidator.MAX_TEXTURE_DIMENSION} — it is silently " +
                                "downsampled at upload"
                        }
                    }
                    "glb" -> {
                        val census = GlbCensus.read(file)
                        if (!census.readable) continue
                        if (census.unsupportedRequiredExtensions.isNotEmpty()) {
                            return PackageValidator.ValidationResult.fail(
                                "${CODE_PREFIX}unsupportedExtension: '${file.name}' requires " +
                                    census.unsupportedRequiredExtensions.joinToString(", ") +
                                    ", which this engine does not implement (its geometry cannot " +
                                    "be measured or drawn)"
                            )
                        }
                        trianglesByPath[path] = census.triangles
                        if (firstSighting) {
                            triangles += census.triangles
                            skinnedTriangles += census.skinnedTriangles
                            for ((clip, duration) in census.animationDurationsSec) {
                                if (duration > GlbCensus.MAX_ANIMATION_SECONDS) {
                                    val seconds = String.format(
                                        java.util.Locale.US, "%.2f", duration
                                    )
                                    warnings += "${CODE_PREFIX}animationLength: '${file.name}' clip " +
                                        "'$clip' is ${seconds}s, above the 18s guidance"
                                }
                            }
                            for (issue in census.attributeFormatIssues) {
                                warnings += "${CODE_PREFIX}vertexFormat: '${file.name}' $issue"
                            }
                            // Category 10 W2 (P-W2.0): WARN-first capacity/workload telemetry.
                            if (census.maxMorphTargetsPerPrimitive > com.example.engine.render.AnimationCapacity.DEFAULT_MAX_MORPH_TARGETS) {
                                warnings += "${CODE_PREFIX}morphTargets: '${file.name}' has " +
                                    "${census.maxMorphTargetsPerPrimitive} morph targets on a primitive " +
                                    "(engine default ${com.example.engine.render.AnimationCapacity.DEFAULT_MAX_MORPH_TARGETS})"
                            }
                            if (census.maxSkinJoints > com.example.engine.render.AnimationCapacity.DEFAULT_MAX_JOINTS) {
                                warnings += "${CODE_PREFIX}skinJoints: '${file.name}' skin has " +
                                    "${census.maxSkinJoints} joints (engine default " +
                                    "${com.example.engine.render.AnimationCapacity.DEFAULT_MAX_JOINTS})"
                            }
                            val declaredFaces = manifestJson.optJSONObject("compatibility")
                                ?.optInt("maxFaces", 1)?.coerceIn(1, com.example.engine.perception.MultiFaceSupport.MAX_SUPPORTED_FACES) ?: 1
                            if (census.morphVertexTargets > 0L &&
                                census.morphVertexTargets * declaredFaces >
                                com.example.engine.render.AnimationCapacity.MAX_MORPH_VERTEX_TARGETS
                            ) {
                                warnings += "${CODE_PREFIX}morphWorkload: '${file.name}' is " +
                                    "${census.morphVertexTargets} vertex-targets × $declaredFaces face(s), above the " +
                                    "${com.example.engine.render.AnimationCapacity.MAX_MORPH_VERTEX_TARGETS} engine budget"
                            }
                        }
                    }
                }
            }
        }

        budgets.maxTriangles?.let { limit ->
            if (triangles > limit) {
                return PackageValidator.ValidationResult.fail(
                    "${CODE_PREFIX}maxTriangles: distinct mesh assets total $triangles triangles " +
                        "(limit $limit)"
                )
            }
        }
        budgets.maxSkinnedTriangles?.let { limit ->
            if (skinnedTriangles > limit) {
                return PackageValidator.ValidationResult.fail(
                    "${CODE_PREFIX}maxSkinnedTriangles: distinct mesh assets total " +
                        "$skinnedTriangles skinned triangles (limit $limit)"
                )
            }
        }
        if (triangles > PackageValidator.MAX_TRIANGLES) {
            warnings += "${CODE_PREFIX}maxTriangles: distinct mesh assets total $triangles " +
                "triangles, above the engine cap of ${PackageValidator.MAX_TRIANGLES}"
        }
        if (skinnedTriangles > PackageValidator.MAX_SKINNED_TRIANGLES) {
            warnings += "${CODE_PREFIX}maxSkinnedTriangles: distinct mesh assets total " +
                "$skinnedTriangles skinned triangles, above the engine cap of " +
                "${PackageValidator.MAX_SKINNED_TRIANGLES}"
        }

        warnings += tierTriangleWarnings(manifestJson, assetPathById, trianglesByPath)
        warnings += faceMaskSizeWarnings(manifestJson, packageDir, assetPathById)
        warnings += duplicateTextureWarnings(imageAssets)
        warnings += orphanFileWarnings(manifestJson, packageDir)

        return PackageValidator.ValidationResult.success(warnings)
    }

    /**
     * Category 9 Phase 6 (P18, engine half): declared image assets with identical bytes are
     * duplicate content, not two textures. WARN-first; a package still loads.
     */
    private fun duplicateTextureWarnings(imageAssets: List<Pair<String, File>>): List<String> {
        if (imageAssets.size < 2) return emptyList()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val firstByHash = HashMap<String, String>()
        val out = ArrayList<String>()
        for ((path, file) in imageAssets) {
            if (!file.isFile) continue
            val hash = try {
                digest.reset()
                file.inputStream().use { input ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        digest.update(buf, 0, n)
                    }
                }
                digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            } catch (_: Exception) {
                continue
            }
            val first = firstByHash[hash]
            if (first == null) {
                firstByHash[hash] = path
            } else {
                out += "${CODE_PREFIX}textureDuplicate: '$path' has identical bytes to '$first'"
            }
        }
        return out
    }

    /**
     * Category 9 Phase 6 (P33, engine half): regular files under the package root that no manifest
     * string references (source scripts, reference images, README, validation reports) are reported
     * with their byte contribution to the directory-total budget. An ASTC asset's sibling
     * PNG/JPG/WebP fallback is a known runtime asset and is not an orphan.
     */
    private fun orphanFileWarnings(manifestJson: JSONObject, packageDir: File): List<String> {
        if (!packageDir.isDirectory) return emptyList()
        val referenced = HashSet<String>()
        collectManifestPaths(manifestJson, referenced)
        referenced.add("manifest.json")
        val known = HashSet(referenced)
        for (ref in referenced) {
            if (!ref.endsWith(".astc", ignoreCase = true)) continue
            val base = ref.substringBeforeLast('.')
            for (ext in listOf("png", "jpg", "jpeg", "webp")) known.add("$base.$ext")
        }
        val files = packageDir.walkTopDown()
            .filter { it.isFile }
            .map { it to it.relativeTo(packageDir).path.replace('\\', '/') }
            .sortedBy { it.second }
        val out = ArrayList<String>()
        val seenCanonical = HashSet<String>()
        for ((file, rel) in files) {
            val canonical = try {
                file.canonicalPath
            } catch (_: Exception) {
                file.absolutePath
            }
            if (!seenCanonical.add(canonical)) continue
            if (rel in known) continue
            out += "${CODE_PREFIX}orphanFile: '$rel' is not referenced by the manifest " +
                "(${file.length()} bytes)"
        }
        return out
    }

    private fun collectManifestPaths(value: Any?, out: MutableSet<String>) {
        when (value) {
            is JSONObject -> {
                for (key in value.keys()) collectManifestPaths(value.opt(key), out)
            }
            is JSONArray -> {
                for (i in 0 until value.length()) collectManifestPaths(value.opt(i), out)
            }
            is String -> normalizeRelativePath(value)?.let { out.add(it) }
        }
    }

    private fun normalizeRelativePath(raw: String): String? {
        var s = raw.trim().replace('\\', '/')
        if (s.isEmpty() || s.contains('\n') || s.startsWith("#")) return null
        while (s.startsWith("./")) s = s.substring(2)
        s = s.trimStart('/')
        return s.ifEmpty { null }
    }

    /** P4.7: face-mask role → guidance for the mask texture's longest side, in pixels. */
    enum class FaceMaskRole(val roleName: String, val maxLongestSide: Int) {
        EYE_COLOR("eye color", 64),
        LIPS("lips", 250),
        LASHES_EYESHADOW("lashes/eyeshadow", 300),
        BLUSH_FACE_PAINT("blush/face paint", 450)
    }

    /**
     * P4.7: explicit, role-based face-mask size guidance (WARN-first).
     *
     * A role is inferred only from an explicit node declaration (`type: "eyeColor"`, or a node
     * `region`/`mask` naming a known face-mask region) **and** a material mask asset
     * (`params.mask` / `maskTexture` naming a declared asset). Unknown roles or materials without
     * a mask asset emit no rule; no keyword guessing on arbitrary texture names. Warnings never
     * reject a package.
     */
    private fun faceMaskSizeWarnings(
        manifestJson: JSONObject,
        packageDir: File,
        assetPathById: Map<String, String>
    ): List<String> {
        if (!packageDir.isDirectory) return emptyList()
        val nodes = manifestJson.optJSONArray("nodes") ?: return emptyList()
        val materials = manifestJson.optJSONObject("materials")
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            val role = inferFaceMaskRole(node) ?: continue
            val materialId = node.optString("material", "").trim()
            if (materialId.isEmpty()) continue
            val maskAssetId = materialMaskAssetId(materials, materialId) ?: continue
            val path = assetPathById[maskAssetId] ?: continue
            val file = File(packageDir, path)
            if (!file.isFile) continue
            val dims = ImageDimensions.read(file) ?: continue
            val longest = maxOf(dims.first, dims.second)
            if (longest <= role.maxLongestSide) continue
            if (!seen.add("${file.name}|${role.name}")) continue
            out += "${CODE_PREFIX}faceMaskSize: '${file.name}' is ${dims.first}x${dims.second} " +
                "(longest edge $longest), above the ${role.roleName} guidance of " +
                "${role.maxLongestSide}px"
        }
        return out
    }

    internal fun inferFaceMaskRole(node: JSONObject): FaceMaskRole? {
        if (node.optString("type", "").trim().equals("eyeColor", ignoreCase = true)) {
            return FaceMaskRole.EYE_COLOR
        }
        val raw = node.optString(
            "region",
            node.optString("mask", node.optString("faceMeshRegion", ""))
        ).trim()
        if (raw.isEmpty()) return null
        val id = raw.removePrefix("\$mask:").trim().lowercase().replace('-', '_')
        return when (id) {
            "lips", "lips_outer" -> FaceMaskRole.LIPS
            "lashes", "eyelashes", "eyeshadow", "eye_shadow" -> FaceMaskRole.LASHES_EYESHADOW
            "skin", "cheeks", "cheek", "blush", "face_oval", "face_paint", "facepaint" ->
                FaceMaskRole.BLUSH_FACE_PAINT
            else -> null
        }
    }

    private fun materialMaskAssetId(materials: JSONObject?, materialId: String): String? {
        val mat = materials?.optJSONObject(materialId) ?: return null
        val params = mat.optJSONObject("params")
        val candidates = listOf(
            params?.optString("mask", ""),
            params?.optString("maskTexture", ""),
            mat.optString("maskTexture", "")
        )
        for (raw in candidates) {
            val id = raw?.trim().orEmpty()
            if (id.isNotEmpty() && !id.startsWith("$")) return id
        }
        return null
    }

    /**
     * Advisory per-tier geometry report (Category 9 F7).
     *
     * A package that ships LODs declares which node each tier shows. Geometry is counted once per
     * distinct asset overall (all LODs are uploaded, so they are resident), but if a *lower* tier
     * shows MORE triangles than the top tier, the LOD chain is inverted — the device would shed
     * quality by drawing heavier geometry. That is a reporting question, not a rejection, so it can
     * only warn.
     *
     * Selectors follow `Compiler.resolveSelector`: `node:`/`glb:` name a node, `tag:` names a tag,
     * a bare string names a node. Anything that resolves to nothing contributes nothing rather than
     * guessing, and a manifest without `tiers` or `nodes` (every legacy adapter output at install
     * time) produces no report at all.
     */
    private fun tierTriangleWarnings(
        manifestJson: JSONObject,
        assetPathById: Map<String, String>,
        trianglesByPath: Map<String, Long>
    ): List<String> {
        if (trianglesByPath.isEmpty()) return emptyList()
        val nodes = manifestJson.optJSONArray("nodes") ?: return emptyList()
        if (nodes.length() == 0) return emptyList()

        val idToIndex = HashMap<String, Int>()
        val tagToIndices = HashMap<String, MutableList<Int>>()
        val nodeAssetPath = HashMap<Int, String>()
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            val id = node.optString("id", "")
            if (id.isNotEmpty()) idToIndex[id] = i
            val tags = node.optJSONArray("tags")
            if (tags != null) {
                for (t in 0 until tags.length()) {
                    val tag = tags.optString(t, "")
                    if (tag.isNotEmpty()) tagToIndices.getOrPut(tag) { ArrayList() }.add(i)
                }
            }
            val assetId = node.optString("asset", "")
            if (assetId.isNotEmpty()) assetPathById[assetId]?.let { nodeAssetPath[i] = it }
        }

        val tiers = tierEntries(manifestJson)
        if (tiers.isEmpty()) return emptyList()

        val tierTriangles = LinkedHashMap<String, Long>()
        for ((tierId, tier) in tiers) {
            val showSelectors = tier.optJSONArray("show") ?: tier.optJSONArray("visibleNodes")
            val baselineIndex = (0 until nodes.length()).toSet()
            val visible = if (showSelectors != null) {
                resolveSelectorIndices(showSelectors, idToIndex, tagToIndices)
            } else {
                baselineIndex
            } - resolveSelectorIndices(
                tier.optJSONArray("hide") ?: tier.optJSONArray("hideNodes"),
                idToIndex,
                tagToIndices
            )
            var sum = 0L
            val countedPaths = HashSet<String>()
            for (index in visible) {
                val path = nodeAssetPath[index] ?: continue
                if (!countedPaths.add(path)) continue
                sum += trianglesByPath[path] ?: 0L
            }
            tierTriangles[tierId] = sum
        }

        val topTier = tierTriangles.entries.firstOrNull { it.key.equals("A", ignoreCase = true) }
            ?: return emptyList()
        return tierTriangles.entries
            .filter { !it.key.equals("A", ignoreCase = true) && it.value > topTier.value }
            .map {
                "${CODE_PREFIX}maxTriangles: tier '${it.key}' shows ${it.value} triangles, more " +
                    "than tier '${topTier.key}' (${topTier.value}) — the LOD chain looks inverted"
            }
    }

    private fun tierEntries(manifestJson: JSONObject): List<Pair<String, JSONObject>> {
        val array = manifestJson.optJSONArray("tiers")
        if (array != null) {
            val out = ArrayList<Pair<String, JSONObject>>(array.length())
            for (i in 0 until array.length()) {
                val tier = array.optJSONObject(i) ?: continue
                out.add(tier.optString("id", "tier_$i") to tier)
            }
            return out
        }
        val obj = manifestJson.optJSONObject("tiers") ?: return emptyList()
        val out = ArrayList<Pair<String, JSONObject>>()
        for (key in obj.keys()) {
            val tier = obj.optJSONObject(key) ?: continue
            out.add(key to tier)
        }
        return out
    }

    private fun resolveSelectorIndices(
        selectors: JSONArray?,
        idToIndex: Map<String, Int>,
        tagToIndices: Map<String, List<Int>>
    ): Set<Int> {
        if (selectors == null) return emptySet()
        val out = LinkedHashSet<Int>()
        for (i in 0 until selectors.length()) {
            val raw = selectors.optString(i, "").trim()
            if (raw.isEmpty()) continue
            when {
                raw.startsWith("node:") -> idToIndex[raw.substring(5)]?.let { out.add(it) }
                raw.startsWith("tag:") -> tagToIndices[raw.substring(4)]?.let { out.addAll(it) }
                raw.startsWith("glb:") -> {
                    val rest = raw.substring(4)
                    val root = if (rest.contains('/')) rest.substringBefore('/') else rest
                    idToIndex[root]?.let { out.add(it) }
                }
                else -> idToIndex[raw]?.let { out.add(it) }
            }
        }
        return out
    }

    /** Whole-package size: every regular file under [dir], each physical file counted once. */
    private fun directoryBytes(dir: File): Long {
        var total = 0L
        val seen = HashSet<String>()
        dir.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            val canonical = try {
                file.canonicalPath
            } catch (_: Exception) {
                file.absolutePath
            }
            if (seen.add(canonical)) total += file.length()
        }
        return total
    }

    // ---------------------------------------------------------------------------------------------
    // Reading
    // ---------------------------------------------------------------------------------------------

    private class Core(
        val budgets: CompiledBudgets,
        val defects: List<String>,
        val unknownKeys: List<String>
    )

    private fun read(manifestJson: JSONObject): Core {
        if (!manifestJson.has("budgets") || manifestJson.isNull("budgets")) {
            return Core(CompiledBudgets.DEFAULT, emptyList(), emptyList())
        }

        val value = manifestJson.opt("budgets")
        val raw = value as? JSONObject ?: return Core(
            CompiledBudgets.DEFAULT,
            listOf("${CODE_PREFIX}notAnObject: 'budgets' must be a JSON object (got ${typeName(value)})"),
            emptyList()
        )

        val unknownKeys = ArrayList<String>()
        for (key in raw.keys()) {
            if (key !in CompiledBudgets.KEYS) unknownKeys.add(key)
        }

        val defects = ArrayList<String>()
        return Core(readValues(raw, defects), defects, unknownKeys)
    }

    private fun readValues(raw: JSONObject, defects: MutableList<String>): CompiledBudgets {
        var budgets = CompiledBudgets.DEFAULT
        for (spec in SPECS) {
            if (!raw.has(spec.key) || raw.isNull(spec.key)) continue
            val value = readNumber(raw, spec, defects) ?: continue
            budgets = when (spec.key) {
                CompiledBudgets.KEY_MAX_NODES -> budgets.copy(maxNodes = value.toInt())
                CompiledBudgets.KEY_MAX_BEHAVIORS -> budgets.copy(maxBehaviors = value.toInt())
                CompiledBudgets.KEY_MAX_PACKAGE_BYTES -> budgets.copy(maxPackageBytes = value.toLong())
                CompiledBudgets.KEY_MAX_TEXTURE_DIM -> budgets.copy(maxTextureDim = value.toInt())
                CompiledBudgets.KEY_MAX_TRIANGLES -> budgets.copy(maxTriangles = value.toInt())
                CompiledBudgets.KEY_MAX_SKINNED_TRIANGLES -> budgets.copy(maxSkinnedTriangles = value.toInt())
                CompiledBudgets.KEY_MAX_DRAW_CALLS -> budgets.copy(maxDrawCalls = value.toInt())
                CompiledBudgets.KEY_MAX_TARGETS -> budgets.copy(maxTargets = value.toInt())
                CompiledBudgets.KEY_MAX_RENDER_TARGET_BYTES -> budgets.copy(maxRenderTargetBytes = value.toLong())
                CompiledBudgets.KEY_MAX_FRAME_MS_P95 -> budgets.copy(maxFrameMsP95 = value.toFloat())
                CompiledBudgets.KEY_MAX_ACTIVATION_MS -> budgets.copy(maxActivationMs = value.toFloat())
                // Unreachable: SPECS is derived from the same key set the round-trip test pins.
                else -> budgets
            }
        }

        // Cross-field invariant: skinned primitives are a subset of all primitives, so a skinned
        // ceiling above the overall triangle ceiling can never be satisfied by the geometry the
        // overall ceiling already forbids. It is a defect in the declaration itself.
        val triangles = budgets.maxTriangles
        val skinned = budgets.maxSkinnedTriangles
        if (triangles != null && skinned != null && skinned > triangles) {
            defects += "${CODE_PREFIX}${CompiledBudgets.KEY_MAX_SKINNED_TRIANGLES}: declared $skinned exceeds the " +
                "declared ${CompiledBudgets.KEY_MAX_TRIANGLES} of $triangles " +
                "(skinned primitives are a subset of all primitives)"
        }

        return budgets
    }

    /**
     * Reads one declared value and checks type, integrality, signed width and range.
     *
     * A value is read as a number only when it literally is one: a string that happens to spell a
     * number is a declaration defect, not a value, because accepting it would mean the engine
     * silently coerced a ceiling the author did not write as a number.
     *
     * There is deliberately no finiteness check. A non-finite number cannot reach here: `JSONObject`
     * refuses to store one and refuses to parse one out of manifest text (`1e999` raises at parse
     * time in the installer, which rejects the manifest as corrupted). The two float keys have no
     * upper bound to catch an infinity, so if this engine ever reads manifests through a JSON
     * implementation that tolerates one, the check belongs here — it is a property of the parser,
     * not of this method, and a guard against an input no caller can build is untestable code.
     */
    private fun readNumber(raw: JSONObject, spec: KeySpec, defects: MutableList<String>): Double? {
        val value = raw.opt(spec.key)
        if (value !is Number) {
            defects += "${CODE_PREFIX}${spec.key}: declared value must be a number (got ${typeName(value)})"
            return null
        }
        val d = value.toDouble()
        if (spec.kind != Kind.FLOAT && d != Math.floor(d)) {
            defects += "${CODE_PREFIX}${spec.key}: declared value must be a whole number (got ${fmt(d)})"
            return null
        }
        if (spec.kind == Kind.INT && (d < Int.MIN_VALUE.toDouble() || d > Int.MAX_VALUE.toDouble())) {
            defects += "${CODE_PREFIX}${spec.key}: declared ${fmt(d)} does not fit a 32-bit integer"
            return null
        }
        if (spec.kind == Kind.LONG && (d < Long.MIN_VALUE.toDouble() || d > Long.MAX_VALUE.toDouble())) {
            defects += "${CODE_PREFIX}${spec.key}: declared ${fmt(d)} does not fit a 64-bit integer"
            return null
        }
        if (spec.exclusiveMin) {
            if (d <= spec.minValue) {
                defects += "${CODE_PREFIX}${spec.key}: declared ${fmt(d)} must be greater than ${fmt(spec.minValue)}"
                return null
            }
        } else if (d < spec.minValue) {
            defects += "${CODE_PREFIX}${spec.key}: declared ${fmt(d)} is below the minimum ${fmt(spec.minValue)}"
            return null
        }
        val max = spec.maxValue
        if (max != null && d > max) {
            val label = spec.maxLabel.ifEmpty { "the engine cap" }
            defects += "${CODE_PREFIX}${spec.key}: declared ${fmt(d)} exceeds $label"
            return null
        }
        return d
    }

    private fun typeName(value: Any?): String = when (value) {
        null -> "null"
        is String -> "a string"
        is Boolean -> "a boolean"
        is JSONArray -> "an array"
        is JSONObject -> "an object"
        is Number -> "a number"
        else -> "an unsupported type"
    }

    /** Integral values print without a trailing `.0`, so a message reads as the manifest does. */
    private fun fmt(value: Double): String =
        if (value.isFinite() && value == Math.floor(value) && Math.abs(value) < 1e15) {
            value.toLong().toString()
        } else {
            value.toString()
        }
}
