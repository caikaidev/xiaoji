package com.fuji.foundation.log

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

class DiagnosticArchiveTest {
    @Test fun credentialsAreRemovedAndArchiveRemainsReadable() {
        val file = File.createTempFile("diagnostic", ".zip")
        try {
            DiagnosticArchive.write(file, mapOf("status.txt" to
                "sdk=ok\nBearer secret-value\nurl=wss://host/ws?token=xyz\napiKey=another\nknown-value"), listOf("known-value"))
            ZipFile(file).use { zip ->
                val text = zip.getInputStream(zip.getEntry("status.txt")).bufferedReader().readText()
                assertTrue(text.contains("sdk=ok"))
                listOf("secret-value", "xyz", "another", "known-value").forEach { assertFalse(text.contains(it)) }
            }
        } finally { file.delete() }
    }
    @Test fun unsafeEntryNameIsRejectedAndTemporaryArchiveDeleted() {
        val file = File.createTempFile("diagnostic", ".zip")
        try {
            assertThrows(IllegalArgumentException::class.java) { DiagnosticArchive.write(file, mapOf("../x" to "x"), emptyList()) }
            assertFalse(file.exists())
        } finally { file.delete() }
    }
}
