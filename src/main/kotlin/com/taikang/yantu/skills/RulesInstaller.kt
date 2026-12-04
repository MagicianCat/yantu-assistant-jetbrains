package com.taikang.yantu.skills

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.text.Normalizer
import java.util.Locale

class RulesInstaller {
    private data class Operation(val target: Path, val bytes: ByteArray, val previous: ByteArray?)

    @Synchronized
    fun install(archive: ByteArray, root: Path, confirm: (List<String>) -> Boolean): Int? {
        val entries = SafeZip.read(archive).filter {
            !it.directory && !it.name.startsWith("__MACOSX/") && it.name.substringAfterLast('/') != ".DS_Store"
        }
        val roots = entries.mapNotNull {
            val parts = it.name.split('/')
            val index = parts.dropLast(1).indexOf("rules")
            if (index < 0) null else parts.take(index + 1).joinToString("/") + "/"
        }.distinct()
        require(roots.size <= 1) { "规约包包含多个 rules 目录" }
        val prefix = roots.singleOrNull()
        val directory = root.resolve(".codebuddy/rules")
        val names = mutableSetOf<String>()
        val operations = entries.filter {
            if (prefix != null) it.name.startsWith(prefix)
            else it.name.endsWith(".mdc", true) || it.name.endsWith(".md", true)
        }.map {
            val relative = it.name.removePrefix(prefix.orEmpty())
            require(relative.split('/').none { part -> part.isEmpty() || part == "." || part == ".." ||
                part.any { char -> char == ':' || char.code < 32 } }) { "规约包路径无效" }
            require(names.add(Normalizer.normalize(relative, Normalizer.Form.NFC).lowercase(Locale.ROOT))) { "规约包路径重复" }
            val target = directory.resolve(relative).normalize()
            require(target.startsWith(directory)) { "规约包路径无效" }
            checkParents(root, target.parent)
            Operation(target, it.bytes, existingBytes(target))
        }
        require(operations.isNotEmpty()) { "规约包中没有可安装的规约文件" }
        require(names.none { name ->
            val parts = name.split('/')
            (1 until parts.size).any { parts.take(it).joinToString("/") in names }
        }) { "规约包存在文件与目录路径冲突" }
        val conflicts = operations.filter { it.previous != null }.map { directory.relativize(it.target).toString() }
        if (conflicts.isNotEmpty() && !confirm(conflicts)) return null
        val written = mutableListOf<Operation>()
        try {
            for (item in operations) {
                checkParents(root, item.target.parent)
                Files.createDirectories(item.target.parent)
                require(existingBytes(item.target).contentEquals(item.previous)) { "规约文件已变动，请重试" }
                val temp = Files.createTempFile(item.target.parent, ".yantu-rule-", ".tmp")
                try {
                    Files.write(temp, item.bytes)
                    if (item.previous == null) Files.move(temp, item.target)
                    else Files.move(temp, item.target, REPLACE_EXISTING)
                    written.add(item)
                } finally { Files.deleteIfExists(temp) }
            }
        } catch (failure: Exception) {
            for (item in written.asReversed()) runCatching {
                if (item.previous == null) Files.deleteIfExists(item.target) else Files.write(item.target, item.previous)
            }.onFailure { failure.addSuppressed(it) }
            throw failure
        }
        return written.size
    }

    private fun checkParents(root: Path, parent: Path) {
        var dir = root
        for (part in root.relativize(parent)) {
            dir = dir.resolve(part)
            require(!Files.exists(dir, NOFOLLOW_LINKS) || Files.isDirectory(dir, NOFOLLOW_LINKS)) { "规约安装目录不是普通目录" }
        }
    }

    private fun existingBytes(file: Path): ByteArray? {
        if (!Files.exists(file, NOFOLLOW_LINKS)) return null
        require(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "规约目标不是普通文件" }
        return Files.readAllBytes(file)
    }
}
