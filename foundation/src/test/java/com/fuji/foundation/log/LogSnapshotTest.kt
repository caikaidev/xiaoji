package com.fuji.foundation.log

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.RandomAccessFile
import java.util.zip.ZipFile

class LogSnapshotTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `快照只读取捕获时的内容并允许原文件持续追加`() {
        val source = temporary.newFile("today.log").apply { writeText("旧日志\n") }
        val target = temporary.newFile("snapshot.zip")
        LogSnapshot.capture(listOf(source)).use { snapshot ->
            source.appendText("新日志\n")
            snapshot.writeZip(target)
        }
        ZipFile(target).use { zip ->
            assertEquals("旧日志\n", zip.getInputStream(zip.getEntry(source.name)).reader().readText())
        }
        assertEquals("旧日志\n新日志\n", source.readText())
    }

    @Test fun `跨天删除旧日志不影响已捕获的文件句柄`() {
        val source = temporary.newFile("yesterday.log").apply { writeText("昨天\n") }
        val target = temporary.newFile("snapshot.zip")
        LogSnapshot.capture(listOf(source)).use { snapshot ->
            assertTrue(source.delete())
            snapshot.writeZip(target)
        }
        ZipFile(target).use { zip ->
            assertEquals("昨天\n", zip.getInputStream(zip.getEntry(source.name)).reader().readText())
        }
    }

    @Test fun `归档包含所有捕获文件且排除之后新增的文件`() {
        val first = temporary.newFile("first.log").apply { writeText("一") }
        val second = temporary.newFile("second.log").apply { writeText("二") }
        val target = temporary.newFile("snapshot.zip")
        LogSnapshot.capture(listOf(first, second)).use { snapshot ->
            temporary.newFile("third.log").writeText("三")
            snapshot.writeZip(target)
        }
        ZipFile(target).use { zip -> assertEquals(listOf("first.log", "second.log"), zip.entries().toList().map { it.name }) }
    }

    @Test fun `截短中的文件使归档失败并移除不完整的临时文件`() {
        val source = temporary.newFile("today.log").apply { writeText("完整日志") }
        val target = temporary.newFile("snapshot.zip")
        LogSnapshot.capture(listOf(source)).use { snapshot ->
            RandomAccessFile(source, "rw").use { it.setLength(0) }
            assertThrows(IOException::class.java) { snapshot.writeZip(target) }
        }
        assertFalse(target.exists())
    }
}
