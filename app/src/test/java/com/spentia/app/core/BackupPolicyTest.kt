package com.spentia.app.core

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.w3c.dom.Element

/**
 * PRIV-01 regression tests: the platform backup/extraction policy.
 *
 * These are CONFIGURATION tests — they read the source manifest and
 * the two rule files Android merges into the APK, and pin the exact
 * policy. They do not simulate a physical device-to-device migration
 * and do not need Robolectric: plain JVM parsing is enough.
 *
 * Policy under test:
 * - allowBackup stays enabled (keeps API 31+ device-to-device
 *   migration working and preserves reinstall UX).
 * - Legacy full-backup (API <31): one rule set for all transports —
 *   the whole app-data directory is excluded, so financial data can
 *   never reach a cloud backup on old Android. Migration there uses
 *   the manual SAF export/import.
 * - API 31+ cloud-backup: same total exclusion — nothing leaves via
 *   Google Drive auto backup.
 * - API 31+ device-transfer: everything migrates EXCEPT the debug
 *   notification log (raw notification text, never needed for
 *   recovery) — the database, preferences, automatic backups and the
 *   recovery slot all carry over.
 */
@RunWith(JUnit4::class)
class BackupPolicyTest {

    private data class Rule(
        val section: String,
        val tag: String,
        val domain: String?,
        val path: String?
    )

    private fun moduleFile(rel: String): File {
        // Gradle unit tests run with the module dir as CWD; fall back
        // to the repo root in case the runner differs.
        val candidates = listOf(
            File("app/$rel"),
            File(rel),
            File("../app/$rel")
        )
        return candidates.first { it.isFile }
    }

    private fun document(rel: String) = DocumentBuilderFactory
        .newInstance()
        .apply { isIgnoringComments = true }
        .newDocumentBuilder()
        .parse(moduleFile(rel))

    private fun rules(xml: String): List<Rule> {
        val root = document(xml).documentElement
        // Legacy files make the section itself the root element;
        // extraction-rules nest sections under <data-extraction-rules>.
        val sections = if (root.tagName == "full-backup-content") {
            listOf(root)
        } else {
            (0 until root.childNodes.length)
                .mapNotNull { root.childNodes.item(it) as? Element }
        }
        return sections.flatMap { section ->
            (0 until section.childNodes.length)
                .mapNotNull { section.childNodes.item(it) as? Element }
                .map { node ->
                    Rule(
                        section = section.tagName,
                        tag = node.tagName,
                        domain = node.getAttribute("domain").ifEmpty { null },
                        path = node.getAttribute("path").ifEmpty { null }
                    )
                }
        }
    }

    @Test
    fun `allowBackup stays enabled in the manifest`() {
        val app = document("src/main/AndroidManifest.xml")
            .getElementsByTagName("application").item(0) as Element
        assertEquals("true", app.getAttribute("android:allowBackup"))
        assertEquals(
            "@xml/backup_rules",
            app.getAttribute("android:fullBackupContent")
        )
        assertEquals(
            "@xml/data_extraction_rules",
            app.getAttribute("android:dataExtractionRules")
        )
    }

    @Test
    fun `legacy full backup excludes the entire app data directory`() {
        assertEquals(
            listOf(Rule("full-backup-content", "exclude", "root", ".")),
            rules("src/main/res/xml/backup_rules.xml")
        )
    }

    @Test
    fun `cloud backup excludes the entire app data directory`() {
        assertEquals(
            listOf(Rule("cloud-backup", "exclude", "root", ".")),
            rules("src/main/res/xml/data_extraction_rules.xml")
                .filter { it.section == "cloud-backup" }
        )
    }

    @Test
    fun `device transfer is explicit and only drops the notification log`() {
        assertEquals(
            listOf(
                Rule("device-transfer", "exclude", "sharedpref", "notif_log.xml")
            ),
            rules("src/main/res/xml/data_extraction_rules.xml")
                .filter { it.section == "device-transfer" }
        )
    }

    @Test
    fun `no rule file contains an include that could re-expose data`() {
        listOf(
            "src/main/res/xml/backup_rules.xml",
            "src/main/res/xml/data_extraction_rules.xml"
        ).forEach { file ->
            assertFalse(
                "unexpected <include> in $file",
                rules(file).any { it.tag == "include" }
            )
        }
    }

    @Test
    fun `every sensitive artifact is covered by the cloud exclusion`() {
        // Under "exclude domain=root path=." every path inside the app
        // data dir is excluded by construction — this test pins the
        // sensitive inventory so a future narrower rule must name them.
        val sensitive = listOf(
            "databases/spentia.db",              // Room: expenses + rawText
            "databases/spentia.db-wal",
            "databases/spentia.db-shm",
            "shared_prefs/notif_log.xml",        // raw notification text
            "shared_prefs/spentia_settings.xml", // bank apps + consents
            "shared_prefs/auto_backups.xml",
            "shared_prefs/installment_reminders.xml",
            "files/auto_backups/",               // BAK-02a local backups
            "files/recovery/"                    // BAK-02b snapshot
        )
        val cloudExcludes = rules("src/main/res/xml/data_extraction_rules.xml")
            .filter { it.section == "cloud-backup" && it.tag == "exclude" }
        val legacyExcludes = rules("src/main/res/xml/backup_rules.xml")
            .filter { it.tag == "exclude" }

        sensitive.forEach { rel ->
            assertTrue(
                "$rel not covered by cloud-backup rules",
                coversAny(cloudExcludes, rel)
            )
            assertTrue(
                "$rel not covered by legacy backup rules",
                coversAny(legacyExcludes, rel)
            )
        }
    }

    /** A rule covers a path if it is the root catch-all or an exact /
     * directory-prefix match inside the path's domain. */
    private fun coversAny(excludes: List<Rule>, relPath: String): Boolean {
        val domain = when {
            relPath.startsWith("databases/") -> "database"
            relPath.startsWith("shared_prefs/") -> "sharedpref"
            relPath.startsWith("files/") -> "file"
            else -> "root"
        }
        val local = relPath.substringAfter('/')
        return excludes.any { r ->
            when {
                r.domain == "root" && r.path == "." -> true
                r.domain != domain -> false
                r.path == null -> false
                r.path.endsWith("/") -> local.startsWith(r.path)
                else -> r.path == local || r.path == relPath
            }
        }
    }
}
