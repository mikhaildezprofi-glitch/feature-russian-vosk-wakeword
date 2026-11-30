package com.openclaw.assistant.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoskModelManagerTest {

    @Test
    fun safeArchiveEntryPath_stripsExpectedModelRoot() {
        assertEquals(
            "am/final.mdl",
            VoskModelManager.safeArchiveEntryPath("vosk-model-small-ru-0.22/am/final.mdl")
        )
    }

    @Test
    fun safeArchiveEntryPath_rejectsPathTraversal() {
        assertNull(
            VoskModelManager.safeArchiveEntryPath(
                "vosk-model-small-ru-0.22/../../outside.txt"
            )
        )
        assertNull(
            VoskModelManager.safeArchiveEntryPath(
                "vosk-model-small-ru-0.22\\\\..\\\\outside.txt"
            )
        )
    }

    @Test
    fun safeArchiveEntryPath_rejectsAbsoluteAndUnexpectedRoots() {
        assertNull(VoskModelManager.safeArchiveEntryPath("/vosk-model-small-ru-0.22/am/final.mdl"))
        assertNull(VoskModelManager.safeArchiveEntryPath("another-model/am/final.mdl"))
    }

    @Test
    fun isValidModelDirectory_requiresAllCoreRussianModelFiles() {
        val directory = createTempDir(prefix = "vosk-model-test-")
        try {
            val required = listOf(
                "am/final.mdl",
                "conf/mfcc.conf",
                "conf/model.conf",
                "graph/Gr.fst",
                "graph/HCLr.fst",
                "graph/phones/word_boundary.int"
            )
            required.forEach { relative ->
                val file = File(directory, relative)
                file.parentFile?.mkdirs()
                file.writeBytes(byteArrayOf(1))
            }

            assertTrue(VoskModelManager.isValidModelDirectory(directory))
            File(directory, "graph/HCLr.fst").delete()
            assertFalse(VoskModelManager.isValidModelDirectory(directory))
        } finally {
            directory.deleteRecursively()
        }
    }
}
