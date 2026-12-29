package com.ricogate.mcp.security

import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet

data class MountedRoot(
    val alias: String,
    val path: Path,
    val readOnly: Boolean = false
)

data class ResolvedTarget(
    val absolutePath: Path,
    val relPath: String,
    val rootAlias: String?,
    val rootPath: Path,
    val isReadOnlyRoot: Boolean
)

class PathGuard(
    private val primaryRoot: Path,
    private val extraRoots: Map<String, MountedRoot> = emptyMap(),
    private val protectSecrets: Boolean = true,
    private val workspaceReadOnly: Boolean = false,
    private val primaryReadOnly: Boolean = false,
    private val protectSecretsProvider: () -> Boolean = { protectSecrets }
) {
    private val isWindows: Boolean = System.getProperty("os.name", "").lowercase().contains("win")

    private val aliasMap: Map<String, MountedRoot> = buildMap {
        for ((k, v) in extraRoots) {
            put(k.trim().lowercase(), v)
            put(v.alias.trim().lowercase(), v)
        }
    }

    fun primaryRootPath(): Path = primaryRoot.toAbsolutePath().normalize()
    fun mountedExtraRoots(): List<MountedRoot> = extraRoots.values.toList()
    fun isSecretGuardEnabled(): Boolean = protectSecretsProvider()
    fun isWorkspaceReadOnly(): Boolean = workspaceReadOnly

    fun resolve(inputPath: String, requireWrite: Boolean = false): ResolvedTarget {
        val raw = inputPath.ifEmpty { "." }
        if ('\u0000' in raw) {
            throw CodedError("INVALID_PATH", "Path contains null byte")
        }

        val primaryCanon = resolveCanonicalPath(primaryRoot.toAbsolutePath().normalize())

        val aliasMatch = ALIAS_REGEX.matchEntire(raw)
        if (aliasMatch != null) {
            val aliasKey = aliasMatch.groupValues[1].lowercase()
            val mounted = aliasMap[aliasKey]
                ?: throw CodedError("INVALID_ALIAS", "Unknown mounted root alias \"@$aliasKey\"")
            val sub = aliasMatch.groupValues[2].ifEmpty { "." }
            if (isAbsoluteString(sub)) {
                throw CodedError("OUTSIDE_JAIL", "Absolute subpath not allowed inside @$aliasKey")
            }
            val rootCanon = resolveCanonicalPath(mounted.path.toAbsolutePath().normalize())
            return resolveInsideRoot(
                rawInput = raw,
                subPath = sub,
                rootCanon = rootCanon,
                rootAlias = mounted.alias,
                isReadOnlyRoot = mounted.readOnly,
                requireWrite = requireWrite
            )
        }

        if (isAbsoluteString(raw)) {
            val absCandidate = try {
                Path.of(raw).toAbsolutePath().normalize()
            } catch (e: InvalidPathException) {
                if (isSecretGuardEnabled() && SecretGuard.isSensitiveRelPath(raw)) {
                    throw CodedError("SECRET_BLOCKED", "Access to sensitive path blocked by Secret Guard")
                }
                throw CodedError("INVALID_PATH", "Invalid path: $raw", cause = e)
            }
            val canonical = resolveCanonicalPath(absCandidate)
            if (!isOutsideRoot(primaryCanon, canonical)) {
                return finalizeResolved(
                    rawInput = raw,
                    canonical = canonical,
                    rootCanon = primaryCanon,
                    rootAlias = null,
                    isReadOnlyRoot = primaryReadOnly,
                    requireWrite = requireWrite
                )
            }
            for (mounted in extraRoots.values) {
                val extraCanon = resolveCanonicalPath(mounted.path.toAbsolutePath().normalize())
                if (!isOutsideRoot(extraCanon, canonical)) {
                    return finalizeResolved(
                        rawInput = raw,
                        canonical = canonical,
                        rootCanon = extraCanon,
                        rootAlias = mounted.alias,
                        isReadOnlyRoot = mounted.readOnly,
                        requireWrite = requireWrite
                    )
                }
            }
            throw CodedError("OUTSIDE_JAIL", "Path escapes workspace folder jail: $inputPath")
        }

        return resolveInsideRoot(
            rawInput = raw,
            subPath = raw,
            rootCanon = primaryCanon,
            rootAlias = null,
            isReadOnlyRoot = primaryReadOnly,
            requireWrite = requireWrite
        )
    }

    private fun resolveInsideRoot(
        rawInput: String,
        subPath: String,
        rootCanon: Path,
        rootAlias: String?,
        isReadOnlyRoot: Boolean,
        requireWrite: Boolean
    ): ResolvedTarget {
        if (isSecretGuardEnabled() && SecretGuard.isSensitiveRelPath(subPath)) {
            throw CodedError("SECRET_BLOCKED", "Access to sensitive file \"$rawInput\" is blocked by Secret Guard")
        }
        val candidate = try {
            rootCanon.resolve(subPath).normalize()
        } catch (e: InvalidPathException) {
            throw CodedError("INVALID_PATH", "Invalid path: $rawInput", cause = e)
        }
        val canonical = resolveCanonicalPath(candidate)
        if (isOutsideRoot(rootCanon, canonical)) {
            throw CodedError("OUTSIDE_JAIL", "Path escapes workspace folder jail: $rawInput")
        }
        return finalizeResolved(
            rawInput = rawInput,
            canonical = canonical,
            rootCanon = rootCanon,
            rootAlias = rootAlias,
            isReadOnlyRoot = isReadOnlyRoot,
            requireWrite = requireWrite
        )
    }

    private fun finalizeResolved(
        rawInput: String,
        canonical: Path,
        rootCanon: Path,
        rootAlias: String?,
        isReadOnlyRoot: Boolean,
        requireWrite: Boolean
    ): ResolvedTarget {
        val relInRoot = computeRelPosix(rootCanon, canonical)
        val relPath = when {
            rootAlias == null -> relInRoot
            relInRoot == "." -> "@$rootAlias"
            else -> "@$rootAlias/$relInRoot"
        }

        if (requireWrite && (workspaceReadOnly || isReadOnlyRoot)) {
            val scopeDesc = if (rootAlias != null) "mounted root \"@$rootAlias\"" else "workspace"
            throw CodedError("READ_ONLY", "Write denied: $scopeDesc is read-only")
        }

        if (requireWrite && (SecretGuard.hasGitInternalSegment(relInRoot) || SecretGuard.hasGitInternalSegment(rawInput))) {
            throw CodedError("GIT_PROTECTED", "Writing to git internals is protected: $relPath")
        }

        if (isSecretGuardEnabled() && (SecretGuard.isSensitiveRelPath(relInRoot) || SecretGuard.isSensitiveRelPath(rawInput))) {
            throw CodedError("SECRET_BLOCKED", "Access to sensitive file \"$relPath\" is blocked by Secret Guard")
        }

        return ResolvedTarget(
            absolutePath = canonical,
            relPath = relPath,
            rootAlias = rootAlias,
            rootPath = rootCanon,
            isReadOnlyRoot = isReadOnlyRoot
        )
    }

    fun assertDirHasNoSensitiveFiles(dirAbs: Path, maxDepth: Int = 12, maxEntries: Int = 5000) {
        if (!isSecretGuardEnabled() || !Files.isDirectory(dirAbs)) return
        val base = dirAbs.toAbsolutePath().normalize()
        var visited = 0
        Files.walkFileTree(base, EnumSet.noneOf(FileVisitOption::class.java), maxDepth, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (++visited > maxEntries) {
                    throw CodedError("SECRET_BLOCKED", "Directory too large to verify safely under Secret Guard")
                }
                if (dir != base) {
                    val rel = computeRelPosix(base, dir)
                    if (SecretGuard.isSensitiveRelPath(rel)) {
                        throw CodedError("SECRET_BLOCKED", "Directory contains sensitive path protected by Secret Guard: $rel")
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (++visited > maxEntries) {
                    throw CodedError("SECRET_BLOCKED", "Directory too large to verify safely under Secret Guard")
                }
                val rel = computeRelPosix(base, file)
                if (SecretGuard.isSensitiveRelPath(rel)) {
                    throw CodedError("SECRET_BLOCKED", "Directory contains sensitive file protected by Secret Guard: $rel")
                }
                if (Files.isSymbolicLink(file)) {
                    val target = try { resolveCanonicalPath(file) } catch (_: Exception) { null }
                    if (target != null && SecretGuard.isSensitiveRelPath(target.fileName?.toString().orEmpty())) {
                        throw CodedError("SECRET_BLOCKED", "Directory contains symlink to sensitive file: $rel")
                    }
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun assertDirHasNoGitInternal(dirAbs: Path, maxDepth: Int = 12, maxEntries: Int = 5000) {
        if (!Files.isDirectory(dirAbs)) return
        val base = dirAbs.toAbsolutePath().normalize()
        var visited = 0
        Files.walkFileTree(base, EnumSet.noneOf(FileVisitOption::class.java), maxDepth, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (++visited > maxEntries) {
                    throw CodedError("GIT_PROTECTED", "Directory too large to verify safely for git internals")
                }
                if (dir != base) {
                    val rel = computeRelPosix(base, dir)
                    if (SecretGuard.hasGitInternalSegment(rel)) {
                        throw CodedError("GIT_PROTECTED", "Directory contains protected git internals: $rel")
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (++visited > maxEntries) {
                    throw CodedError("GIT_PROTECTED", "Directory too large to verify safely for git internals")
                }
                val rel = computeRelPosix(base, file)
                if (SecretGuard.hasGitInternalSegment(rel)) {
                    throw CodedError("GIT_PROTECTED", "Directory contains protected git internals: $rel")
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun isOutsideJailRoot(root: Path, target: Path): Boolean = isOutsideRoot(root, target)

    fun relOf(absPath: Path): String {
        val canonical = resolveCanonicalPath(absPath.toAbsolutePath().normalize())
        val primaryCanon = resolveCanonicalPath(primaryRoot.toAbsolutePath().normalize())

        var bestAlias: String? = null
        var bestRoot: Path? = null
        var bestLen = -1

        if (!isOutsideRoot(primaryCanon, canonical)) {
            bestRoot = primaryCanon
            bestLen = primaryCanon.toString().length
        }

        for (mounted in extraRoots.values) {
            val extraCanon = resolveCanonicalPath(mounted.path.toAbsolutePath().normalize())
            if (!isOutsideRoot(extraCanon, canonical)) {
                val len = extraCanon.toString().length
                if (len > bestLen) {
                    bestAlias = mounted.alias
                    bestRoot = extraCanon
                    bestLen = len
                }
            }
        }

        if (bestRoot == null) {
            return canonical.toString().replace('\\', '/')
        }
        val relInRoot = computeRelPosix(bestRoot, canonical)
        return when {
            bestAlias == null -> relInRoot
            relInRoot == "." -> "@$bestAlias"
            else -> "@$bestAlias/$relInRoot"
        }
    }

    fun isWorkspaceRoot(absPath: Path): Boolean {
        val canonical = resolveCanonicalPath(absPath.toAbsolutePath().normalize())
        val primaryCanon = resolveCanonicalPath(primaryRoot.toAbsolutePath().normalize())
        if (pathsEqual(primaryCanon, canonical)) return true
        return extraRoots.values.any { mounted ->
            val extraCanon = resolveCanonicalPath(mounted.path.toAbsolutePath().normalize())
            pathsEqual(extraCanon, canonical)
        }
    }

    private fun pathsEqual(a: Path, b: Path): Boolean {
        val sa = a.normalize().toString()
        val sb = b.normalize().toString()
        return if (isWindows) sa.equals(sb, ignoreCase = true) else sa == sb
    }

    private fun isOutsideRoot(root: Path, target: Path): Boolean {
        val normRoot = root.toAbsolutePath().normalize()
        val normTarget = target.toAbsolutePath().normalize()
        if (isWindows) {
            val rootStr = normRoot.toString().lowercase().trimEnd('\\', '/')
            val targetStr = normTarget.toString().lowercase().trimEnd('\\', '/')
            if (rootStr == targetStr) return false
            return !targetStr.startsWith("$rootStr\\") && !targetStr.startsWith("$rootStr/")
        }
        return !normTarget.startsWith(normRoot)
    }

    private fun computeRelPosix(root: Path, target: Path): String {
        val normRoot = root.toAbsolutePath().normalize()
        val normTarget = target.toAbsolutePath().normalize()
        if (pathsEqual(normRoot, normTarget)) return "."
        val rel = try {
            normRoot.relativize(normTarget).toString().replace('\\', '/')
        } catch (_: IllegalArgumentException) {
            val rStr = normRoot.toString().replace('\\', '/').trimEnd('/')
            val tStr = normTarget.toString().replace('\\', '/')
            if (isWindows && tStr.lowercase().startsWith("${rStr.lowercase()}/")) {
                tStr.substring(rStr.length + 1)
            } else {
                tStr
            }
        }
        return if (rel.isEmpty() || rel == ".") "." else rel
    }

    private fun isAbsoluteString(raw: String): Boolean {
        if (raw.startsWith("/") || raw.startsWith("\\")) return true
        if (WINDOWS_DRIVE_REGEX.containsMatchIn(raw)) return true
        return try {
            Path.of(raw).isAbsolute
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private val ALIAS_REGEX = Regex("^@([^\\\\/]+)(?:[\\\\/](.*))?$")
        private val WINDOWS_DRIVE_REGEX = Regex("^[a-zA-Z]:")
        private const val MAX_SYMLINK_HOPS = 40

        fun resolveCanonicalPath(absPath: Path): Path {
            val normalized = absPath.toAbsolutePath().normalize()
            try {
                return normalized.toRealPath()
            } catch (_: Exception) {
                // Fall through to component-by-component symlink & dangling-symlink resolution
            }

            var cur = normalized.root ?: return normalized
            val queue = ArrayDeque<String>()
            for (i in 0 until normalized.nameCount) {
                queue.addLast(normalized.getName(i).toString())
            }

            var hops = 0
            while (queue.isNotEmpty()) {
                val seg = queue.removeFirst()
                if (seg == "." || seg.isEmpty()) continue
                if (seg == "..") {
                    cur = cur.parent ?: cur
                    continue
                }
                val next = cur.resolve(seg)
                if (Files.isSymbolicLink(next)) {
                    hops++
                    if (hops > MAX_SYMLINK_HOPS) {
                        throw CodedError("OUTSIDE_JAIL", "Too many levels of symbolic links")
                    }
                    val linkTarget = Files.readSymbolicLink(next)
                    val resolved = cur.resolve(linkTarget).normalize()
                    val newRoot = resolved.root
                    if (newRoot != null) {
                        cur = newRoot
                        val prepend = ArrayList<String>(resolved.nameCount)
                        for (i in 0 until resolved.nameCount) {
                            prepend.add(resolved.getName(i).toString())
                        }
                        for (i in prepend.size - 1 downTo 0) {
                            queue.addFirst(prepend[i])
                        }
                    } else {
                        cur = resolved
                    }
                } else if (!Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                    var tail = next
                    while (queue.isNotEmpty()) {
                        tail = tail.resolve(queue.removeFirst())
                    }
                    return tail.normalize()
                } else {
                    cur = try {
                        next.toRealPath()
                    } catch (_: Exception) {
                        next
                    }
                }
            }
            return cur.normalize()
        }
    }
}
