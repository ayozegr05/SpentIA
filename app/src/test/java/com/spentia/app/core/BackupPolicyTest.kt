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
 * the two rule files Android merges into the APK. They do NOT
 * simulate a physical device-to-device migration.
 *
 * Coverage model mirrors AOSP BackupAgent semantics (verified
 * against frameworks/base BackupAgent.java + FullBackup.java):
 * - Every storage domain (root, file, database, sharedpref,
 *   external, device_*) is traversed SEPARATELY; the "root" domain
 *   walk never descends into the dedicated domain directories.
 * - An <exclude> resolves to a canonical File under its domain dir
 *   and matches by EXACT path equality — a directory entry that
 *   matches prunes its whole subtree. So domain="root" path="."
 *   excludes only the app root dir itself, NOT databases/,
 *   shared_prefs/ or files/ — each domain needs its own rule.
 *
 * Policy under test:
 * - allowBackup stays enabled (keeps API 31+ device-to-device
 *   migration working and preserves reinstall UX).
 * - Legacy full-backup (API <31): every writable domain excluded —
 *   no backup transport can carry financial data on old Android;
 *   migration there uses the manual SAF export/import.
 * - API 31+ cloud-backup: same total exclusion.
 * - API 31+ device-transfer: everything migrates EXCEPT the debug
 *   notification log (raw notification text, never needed for
 *   recovery).
 */
@RunWith(JUnit4::class)
class BackupPolicyTest {

    private data class Rule(
        val section: String,
        val tag: String,
        val domain: String,
        val path: String?
    )

    /** Domains the framework walks during full backup (from
     * FullBackup.getTokenForXmlDomain). */
    private val backupDomains = listOf(
        "root", "file", "database", "sharedpref", "external",
        "device_root", "device_file", "device_database", "device_sharedpref"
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
                        domain = node.getAttribute("domain"),
                        path = node.getAttribute("path").ifEmpty { null }
                    )
                }
        }
    }

    /**
     * AOSP exclusion semantics: a rule covers a path when the rule's
     * resolved location EQUALS the path or sits at a directory
     * boundary above it (the traversal prunes at the matching dir).
     * An omitted path means the domain root itself.
     */
    private fun covers(excludes: List<Rule>, domain: String, rel: String): Boolean =
        excludes.any { r ->
            r.domain == domain &&
                (r.path == null || r.path == "." || rel == r.path ||
                    (r.path.endsWith("/") && rel.startsWith(r.path)))
        }

    private val legacyExcludes
        get() = rules("src/main/res/xml/backup_rules.xml").filter { it.tag == "exclude" }

    private val cloudExcludes
        get() = rules("src/main/res/xml/data_extraction_rules.xml")
            .filter { it.section == "cloud-backup" && it.tag == "exclude" }

    private val transferRules
        get() = rules("src/main/res/xml/data_extraction_rules.xml")
            .filter { it.section == "device-transfer" }

    @Test
    fun `allowBackup stays enabled and both rule files are wired`() {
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
    fun `cloud backup excludes every backupable domain`() {
        backupDomains.forEach { domain ->
            assertTrue(
                "cloud-backup does not fully exclude domain=$domain",
                cloudExcludes.any { it.domain == domain && it.path == "." }
            )
        }
    }

    @Test
    fun `legacy backup excludes every backupable domain`() {
        backupDomains.forEach { domain ->
            assertTrue(
                "legacy rules do not fully exclude domain=$domain",
                legacyExcludes.any { it.domain == domain && it.path == "." }
            )
        }
    }

    @Test
    fun `legacy and cloud exclusions cover the same domains`() {
        assertEquals(
            legacyExcludes.map { it.domain }.sorted(),
            cloudExcludes.map { it.domain }.sorted()
        )
    }

    @Test
    fun `device transfer is explicit and only drops the notification log`() {
        assertEquals(
            listOf(
                Rule("device-transfer", "exclude", "sharedpref", "notif_log.xml")
            ),
            transferRules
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
    fun `sensitive artifacts are excluded from cloud and legacy transports`() {
        // (domain, path inside the domain). Pinned inventory: any new
        // sensitive location must extend this list AND the rules.
        val sensitive = listOf(
            "database" to "spentia.db",            // Room: expenses + rawText
            "database" to "spentia.db-wal",
            "database" to "spentia.db-shm",
            "sharedpref" to "notif_log.xml",       // raw notification text
            "sharedpref" to "spentia_settings.xml",// bank apps + consents
            "sharedpref" to "auto_backups.xml",
            "sharedpref" to "installment_reminders.xml",
            "file" to "auto_backups/",             // BAK-02a local backups
            "file" to "recovery/",                 // BAK-02b snapshot
            "file" to "datastore/"                 // widget prefs
        )
        sensitive.forEach { (domain, rel) ->
            assertTrue(
                "$domain/$rel not excluded from cloud backup",
                covers(cloudExcludes, domain, rel)
            )
            assertTrue(
                "$domain/$rel not excluded from legacy backup",
                covers(legacyExcludes, domain, rel)
            )
        }
    }

    @Test
    fun `device transfer migrates the full recoverable state`() {
        val transferExcludes = transferRules.filter { it.tag == "exclude" }
        // Everything recovery-relevant must migrate …
        val mustMigrate = listOf(
            "database" to "spentia.db",            // incl. restore markers
            "sharedpref" to "spentia_settings.xml",// bank config + consent
            "sharedpref" to "auto_backups.xml",
            "sharedpref" to "installment_reminders.xml",
            "file" to "auto_backups/",             // BAK-02a retention
            "file" to "recovery/"                  // BAK-02b undo slot
        )
        mustMigrate.forEach { (domain, rel) ->
            assertFalse(
                "$domain/$rel would not migrate — recovery on a new " +
                    "device depends on it",
                covers(transferExcludes, domain, rel)
            )
        }
        // … and only the debug notification log stays behind.
        assertTrue(
            "notif_log.xml should not migrate (debug data with raw " +
                "notification text)",
            covers(transferExcludes, "sharedpref", "notif_log.xml")
        )
    }
}
