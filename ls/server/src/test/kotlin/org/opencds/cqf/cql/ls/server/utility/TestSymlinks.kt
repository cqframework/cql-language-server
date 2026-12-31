package org.opencds.cqf.cql.ls.server.utility

import org.junit.jupiter.api.Assumptions.abort
import org.junit.jupiter.api.condition.OS
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * Creates a symbolic link at [link] pointing to [target], or aborts (skips) the calling test where
 * links can't be created, e.g. a Windows runner without the "create symbolic links" privilege.
 *
 * Only "links aren't supported or allowed here" errors skip the test:
 * [UnsupportedOperationException], [SecurityException], and on Windows a [FileSystemException]
 * whose reason contains "privilege" (non-English Windows locales without that word fail rather
 * than skip). Fixture mistakes fail it: [FileAlreadyExistsException] (something already at
 * [link]), [NoSuchFileException], other [FileSystemException]s (such as `AccessDeniedException`),
 * and any error creating [link]'s parent folders.
 */
fun symlinkOrSkip(
    link: Path,
    target: Path,
): Path {
    Files.createDirectories(link.parent)
    return try {
        Files.createSymbolicLink(link, target)
    } catch (e: FileAlreadyExistsException) {
        throw e
    } catch (e: NoSuchFileException) {
        throw e
    } catch (e: FileSystemException) {
        // ERROR_PRIVILEGE_NOT_HELD: "A required privilege is not held by the client."
        val privilegeProblem = OS.WINDOWS.isCurrentOs && e.reason?.contains("privilege", ignoreCase = true) == true
        if (!privilegeProblem) throw e
        abort("cannot create a symbolic link without the privilege: ${e.message}")
    } catch (e: UnsupportedOperationException) {
        abort("symbolic links are not supported here: ${e.message}")
    } catch (e: SecurityException) {
        abort("cannot create a symbolic link here: ${e.message}")
    }
}
