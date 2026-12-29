package net.ryuya_dev.fjhometweaks.ui

import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import net.ryuya_dev.fjhometweaks.BuildConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenseCatalogTest {
    private val assets = File("src/main/assets")
    private val entries = LicenseCatalog.entries
    private val project = "${BuildConfig.APPLICATION_ID}:${BuildConfig.VERSION_NAME}"

    @Test fun catalogCoversTheReleaseRuntimeAndProjectExactlyOnce() {
        val modules = requireNotNull(System.getProperty("releaseRuntimeModules")).split(',')
        val expected = modules.map { if (it.startsWith("androidx.")) "androidx.*" else it }.toSet() + project
        assertEquals(expected.sorted(), entries.map { it.component }.sorted())
    }

    @Test fun everyEntryHasANonemptyAssetAndEveryAssetIsReachable() {
        for (entry in entries) {
            val file = assets.resolve(entry.assetPath)
            assertTrue(entry.component, file.isFile && file.length() > 0)
        }
        val files = assets.resolve("legal").listFiles()!!.map { it.relativeTo(assets).invariantSeparatorsPath }
        assertEquals(files.sorted(), entries.map { it.assetPath }.distinct().sorted())
    }

    @Test fun thirdPartyTextsMatchTheCompleteOriginalFiles() {
        // 見出しだけ残って条文が欠ける場合も検出するため、配布元の全文と照合する。
        val hashes = mapOf(
            "APACHE-2.0.txt" to "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30",
            "DEXKIT-2.3.1.txt" to "41d5f455fd3514b0f0ff15412a8b3252821d59981cc797a23ff817958b16bde3",
            "LIBCXX-1.2.0.txt" to "539dd7aed86e8a4f12cbdd0e6c50c189c7d74847e4fecc64ce2c6ee3a01da38b",
            "KOTLIN-2.5.0.txt" to "a6927dcb7f5e8fc82bae9c40a30d5b273b11ab1ea1c57281d99c83ce1c4c7c89",
            "XPOSED-RUNTIME-KIT-0.2.2.txt" to "a7f6ff4d3a3e4145b02457b7ad2cddc8d4b7c63a45914f6a85d39bb4b34a8fe5",
        )
        for ((name, hash) in hashes) {
            val bytes = assets.resolve("legal/$name").readBytes()
            assertEquals(name, hash, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
        }
    }

    @Test fun dexKitIncludesLgpl3AndGpl3() {
        val text = textFor("org.luckypray:dexkit:2.3.1")
        assertTrue(text.contains("GNU LESSER GENERAL PUBLIC LICENSE"))
        assertTrue(text.contains("4. Combined Works."))
        assertTrue(text.contains("GNU GENERAL PUBLIC LICENSE"))
        assertEquals(2, text.lines().count { it.trim() == "Version 3, 29 June 2007" })
        assertTrue(text.contains("17. Interpretation of Sections 15 and 16."))
    }

    @Test fun apacheComponentsIncludeTheLicenseAndApplicableExceptions() {
        for (entry in entries.filter { "Apache-2.0" in it.license }) {
            val text = textFor(entry.component)
            assertTrue(entry.component, "Version 2.0, January 2004" in text)
            assertTrue(entry.component, "9. Accepting Warranty or Additional Liability." in text)
            if (entry.license == "Apache-2.0") assertEquals("legal/APACHE-2.0.txt", entry.assetPath)
        }
        val libcxx = textFor("dev.rikka.ndk.thirdparty:cxx:1.2.0")
        assertTrue("LLVM Exceptions to the Apache 2.0 License" in libcxx)
        assertTrue("with the conditions of Sections 4(a), 4(b) and 4(d)" in libcxx)
        val kotlin = textFor("org.jetbrains.kotlin:kotlin-stdlib:2.5.0")
        assertTrue("Neither the name of JSR-310 nor the names of its contributors" in kotlin)
        assertTrue("Boost Software License - Version 1.0" in kotlin)
    }

    @Test fun mitTextsPreserveTheRespectiveCopyrightNotices() {
        val app = textFor(project)
        val kit = textFor("dev.ryuya.xposedkit:xposed-runtime-kit:0.2.2")
        assertArrayEquals(File("../LICENSE").readBytes(), assets.resolve("legal/PROJECT-MIT.txt").readBytes())
        assertTrue("Copyright (c) 2026 ryuya" in app.lines())
        assertTrue("Copyright (c) 2026 ryuya0124" in kit.lines())
        for (text in listOf(app, kit)) {
            assertTrue(text.startsWith("MIT License"))
            assertTrue("Permission is hereby granted, free of charge" in text)
            assertTrue("THE SOFTWARE IS PROVIDED \"AS IS\"" in text)
        }
    }

    private fun textFor(component: String): String =
        assets.resolve(entries.single { it.component == component }.assetPath).readText()
}
