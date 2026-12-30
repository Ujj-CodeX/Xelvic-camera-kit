package com.example.engine.pkg

import android.content.Context
import android.util.Log
import com.example.engine.contract.CertificationEvidenceRegistry
import com.example.engine.scene.CompiledEffect
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * PackageInstaller: Transactional installation and verification of .xfilter packages (README Section 6 & 21 Step 3).
 * Sequence:
 * Secure extraction -> strict schema validation -> asset hash/byte verification ->
 * legacy adaptation -> capability negotiation -> reference resolution ->
 * UV/topology validation -> GLB structural validation -> expression compilation ->
 * cycle detection -> property-slot resolution -> tracker-output derivation ->
 * budget measurement -> immutable CompiledEffect.
 */
class PackageInstaller(private val context: Context) {

    companion object {
        private const val TAG = "PackageInstaller"
        private val SAFE_DIR_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")

        /** Component-aware containment: `/a/pkg_evil` must not match root `/a/pkg`. */
        internal fun isEntryWithinRoot(rootDir: File, entryName: String): Boolean {
            if (entryName.isBlank()) return false
            val rootPath = rootDir.canonicalFile.toPath()
            val destPath = File(rootDir.canonicalFile, entryName).canonicalFile.toPath()
            return destPath != rootPath && destPath.startsWith(rootPath)
        }

        /** Manifest/package ids become directory names; reject separators, traversal and odd names. */
        internal fun safeDirectoryName(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return null
            if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains('\u0000')) return null
            if (!SAFE_DIR_NAME.matches(trimmed)) return null
            return trimmed
        }
    }

    sealed class InstallResult {
        data class Success(val effect: CompiledEffect, val packageDir: File) : InstallResult()
        data class Failure(val reason: String, val cause: Throwable? = null) : InstallResult()
    }

    private val filtersRootDir = File(context.filesDir, "filters").apply { mkdirs() }

    @JvmOverloads
    fun installFromZip(
        zipFile: File,
        certificationEvidence: CertificationEvidenceRegistry = CertificationEvidenceRegistry.EMPTY
    ): InstallResult {
        return try {
            zipFile.inputStream().use {
                installFromStream(it, zipFile.nameWithoutExtension, certificationEvidence)
            }
        } catch (e: Exception) {
            InstallResult.Failure("Failed to open package: ${e.message}", e)
        }
    }

    @JvmOverloads
    fun installFromStream(
        inputStream: InputStream,
        packageId: String,
        certificationEvidence: CertificationEvidenceRegistry = CertificationEvidenceRegistry.EMPTY
    ): InstallResult {
        val tempBase = safeDirectoryName(packageId) ?: "pkg"
        val tempDir = File(filtersRootDir, "${tempBase}_tmp_${System.nanoTime()}")
        tempDir.mkdirs()

        return try {
            // 1. Secure extraction with Zip-Slip protection and budget limits
            ZipInputStream(inputStream).use { zis ->
                var entry: ZipEntry?
                var totalBytes = 0L
                val maxBytes = PackageValidator.MAX_PACKAGE_BYTES
                var entryCount = 0
                val maxEntries = 200

                while (zis.nextEntry.also { entry = it } != null) {
                    val curEntry = entry!!
                    entryCount++
                    if (entryCount > maxEntries) {
                        tempDir.deleteRecursively()
                        return InstallResult.Failure("Archive exceeds maximum entry count ($maxEntries)")
                    }

                    if (!isEntryWithinRoot(tempDir, curEntry.name)) {
                        tempDir.deleteRecursively()
                        return InstallResult.Failure("Illegal Zip entry path traversal: ${curEntry.name}")
                    }

                    val destFile = File(tempDir.canonicalFile, curEntry.name)

                    if (curEntry.isDirectory) {
                        destFile.mkdirs()
                    } else {
                        destFile.parentFile?.mkdirs()
                        FileOutputStream(destFile).use { fos ->
                            val buf = ByteArray(8192)
                            var read: Int
                            while (zis.read(buf).also { read = it } != -1) {
                                totalBytes += read
                                if (totalBytes > maxBytes) {
                                    tempDir.deleteRecursively()
                                    return InstallResult.Failure("Archive uncompressed size exceeds limit ($maxBytes bytes)")
                                }
                                fos.write(buf, 0, read)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }

            // 2. Validate manifest existence (unwrapping a single top-level directory if the zip was packaged with a root folder)
            var manifestFile = File(tempDir, "manifest.json")
            if (!manifestFile.exists()) {
                val topEntries = tempDir.listFiles() ?: emptyArray()
                val singleSubDir = topEntries.singleOrNull { it.isDirectory }
                if (singleSubDir != null && File(singleSubDir, "manifest.json").exists()) {
                    for (child in singleSubDir.listFiles() ?: emptyArray()) {
                        val dest = File(tempDir, child.name)
                        if (!child.renameTo(dest)) {
                            child.copyRecursively(dest, overwrite = true)
                            child.deleteRecursively()
                        }
                    }
                    singleSubDir.deleteRecursively()
                    manifestFile = File(tempDir, "manifest.json")
                }
            }
            if (!manifestFile.exists()) {
                tempDir.deleteRecursively()
                return InstallResult.Failure("Package missing required manifest.json")
            }

            val manifestText = manifestFile.readText()
            val manifestJson = JSONObject(manifestText)
            val valResult = PackageValidator.validateManifest(manifestJson, certificationEvidence)
            if (!valResult.isValid) {
                tempDir.deleteRecursively()
                return InstallResult.Failure("Manifest validation failed: ${valResult.errorReason}")
            }
            for (warning in valResult.warnings) Log.w(TAG, "install $packageId: $warning")

            // 3. Validate assets (hashes, byte counts, signatures, and GLB structure)
            val assetsArr = manifestJson.optJSONArray("assets")
            if (assetsArr != null) {
                for (i in 0 until assetsArr.length()) {
                    val a = assetsArr.getJSONObject(i)
                    val assetPath = a.optString("path", a.optString("uri", ""))
                    val assetFile = File(tempDir, assetPath)
                    val sha = a.optString("sha256", null)
                    val bytes = if (a.has("bytes")) a.getLong("bytes") else null

                    val assetVal = PackageValidator.validateAssetFile(assetFile, sha, bytes)
                    if (!assetVal.isValid) {
                        tempDir.deleteRecursively()
                        return InstallResult.Failure("Asset validation failed for $assetPath: ${assetVal.errorReason}")
                    }
                }
            }

            // 3b. Content budgets (Category 9 P2.2): whole-directory bytes, intrinsic texture
            // dimensions and distinct-asset geometry. Separate from manifest validation because it
            // needs the extracted files; a declared ceiling can only be checked once they exist.
            val contentVal = PackageBudgets.validateContent(manifestJson, tempDir)
            if (!contentVal.isValid) {
                tempDir.deleteRecursively()
                return InstallResult.Failure("Package budget check failed: ${contentVal.errorReason}")
            }
            for (warning in contentVal.warnings) Log.w(TAG, "install $packageId: $warning")

            // 4. Compile effect (resolves selectors, paths, params, expressions, cycles, topology, budgets)
            val compiled = try {
                Compiler.compile(manifestJson, tempDir, certificationEvidence = certificationEvidence)
            } catch (e: Exception) {
                tempDir.deleteRecursively()
                return InstallResult.Failure("Compilation failed: ${e.message}", e)
            }

            // 5. Commit directory transactionally with rollback. The previous directory is moved
            // aside, never deleted first; a failed commit or final re-compile restores it.
            val manifestId = manifestJson.optString("id", "").trim()
            val requestedId = if (manifestId.isNotEmpty() && packageId.startsWith("user_pkg_")) {
                manifestId
            } else {
                packageId
            }
            val resolvedId = safeDirectoryName(requestedId)
            if (resolvedId == null) {
                tempDir.deleteRecursively()
                return InstallResult.Failure("Invalid package id '$requestedId' for package directory")
            }
            val finalTargetDir = File(filtersRootDir, resolvedId)
            val backupDir = File(filtersRootDir, "${resolvedId}_backup_${System.nanoTime()}")
            var backupCreated = false
            if (finalTargetDir.exists()) {
                if (!finalTargetDir.renameTo(backupDir)) {
                    tempDir.deleteRecursively()
                    return InstallResult.Failure("Failed to stage existing package '$resolvedId' for rollback")
                }
                backupCreated = true
            }
            if (!tempDir.renameTo(finalTargetDir)) {
                if (backupCreated) backupDir.renameTo(finalTargetDir)
                tempDir.deleteRecursively()
                return InstallResult.Failure("Failed to commit package directory transactionally")
            }

            // Re-compile pointing to the committed directory path. On failure, delete the new
            // directory and restore the previous package (if one existed).
            val finalCompiled = try {
                Compiler.compile(manifestJson, finalTargetDir, certificationEvidence = certificationEvidence)
            } catch (e: Exception) {
                finalTargetDir.deleteRecursively()
                val restored = if (backupCreated) backupDir.renameTo(finalTargetDir) else true
                if (!restored) {
                    return InstallResult.Failure(
                        "Compilation failed after commit and rollback could not restore previous package '$resolvedId': ${e.message}",
                        e
                    )
                }
                return InstallResult.Failure("Compilation failed after commit: ${e.message}", e)
            }
            if (backupCreated) backupDir.deleteRecursively()
            InstallResult.Success(finalCompiled, finalTargetDir)
        } catch (e: Exception) {
            tempDir.deleteRecursively()
            InstallResult.Failure("Installation error: ${e.message}", e)
        }
    }

    /**
     * Revalidate persisted package content before trusting it (README Section 6).
     */
    @JvmOverloads
    fun revalidatePersistedPackage(
        packageDir: File,
        certificationEvidence: CertificationEvidenceRegistry = CertificationEvidenceRegistry.EMPTY
    ): PackageValidator.ValidationResult {
        if (!packageDir.exists() || !packageDir.isDirectory) {
            return PackageValidator.ValidationResult.fail("Package directory does not exist: ${packageDir.path}")
        }
        val manifestFile = File(packageDir, "manifest.json")
        if (!manifestFile.exists()) {
            return PackageValidator.ValidationResult.fail("Missing manifest.json in ${packageDir.name}")
        }

        val manifestJson = try {
            JSONObject(manifestFile.readText())
        } catch (e: Exception) {
            return PackageValidator.ValidationResult.fail("Corrupted manifest.json: ${e.message}")
        }

        val manifestVal = PackageValidator.validateManifest(manifestJson, certificationEvidence)
        if (!manifestVal.isValid) return manifestVal
        for (warning in manifestVal.warnings) Log.w(TAG, "revalidate ${packageDir.name}: $warning")

        val assetsArr = manifestJson.optJSONArray("assets")
        if (assetsArr != null) {
            for (i in 0 until assetsArr.length()) {
                val a = assetsArr.getJSONObject(i)
                val assetPath = a.optString("path", "").ifEmpty { a.optString("uri", "") }
                if (assetPath.isBlank()) {
                    return PackageValidator.ValidationResult.fail(
                        "Asset entry missing 'path' or 'uri' in ${packageDir.name}"
                    )
                }
                val assetFile = File(packageDir, assetPath)
                val sha = a.optString("sha256", null)
                val bytes = if (a.has("bytes")) a.getLong("bytes") else null

                val assetVal = PackageValidator.validateAssetFile(assetFile, sha, bytes)
                if (!assetVal.isValid) return assetVal
            }
        }

        val contentVal = PackageBudgets.validateContent(manifestJson, packageDir)
        if (!contentVal.isValid) return contentVal
        for (warning in contentVal.warnings) Log.w(TAG, "revalidate ${packageDir.name}: $warning")

        // Warnings are returned as well as logged: a caller that quarantines or reports a package
        // needs the reason the package was accepted *with advice*, not only the log line.
        return PackageValidator.ValidationResult.success(manifestVal.warnings + contentVal.warnings)
    }
}
