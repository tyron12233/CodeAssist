package dev.ide.deps.impl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The file names a remote repository keeps a `-SNAPSHOT` version's files under. */
class MavenSnapshotsTest {
    private val dir = "io/papermc/paper/paper-api/1.21.4-R0.1-SNAPSHOT"
    private val metadata = """
        <metadata><versioning>
          <snapshot><timestamp>20250316.123456</timestamp><buildNumber>42</buildNumber></snapshot>
          <snapshotVersions>
            <snapshotVersion><extension>jar</extension><value>1.21.4-R0.1-20250316.123456-42</value></snapshotVersion>
            <snapshotVersion><classifier>sources</classifier><extension>jar</extension><value>1.21.4-R0.1-20250316.120000-41</value></snapshotVersion>
            <snapshotVersion><extension>pom</extension><value>1.21.4-R0.1-20250316.123456-42</value></snapshotVersion>
          </snapshotVersions>
        </versioning></metadata>
    """

    @Test
    fun eachFileGetsTheValueListedForItsClassifierAndExtension() {
        assertEquals("$dir/paper-api-1.21.4-R0.1-20250316.123456-42.jar", MavenSnapshots.remoteRel("$dir/paper-api-1.21.4-R0.1-SNAPSHOT.jar", metadata))
        assertEquals("$dir/paper-api-1.21.4-R0.1-20250316.123456-42.pom", MavenSnapshots.remoteRel("$dir/paper-api-1.21.4-R0.1-SNAPSHOT.pom", metadata))
        assertEquals("$dir/paper-api-1.21.4-R0.1-20250316.120000-41-sources.jar", MavenSnapshots.remoteRel("$dir/paper-api-1.21.4-R0.1-SNAPSHOT-sources.jar", metadata))
    }

    @Test
    fun withoutAListingTheNewestTimestampAndBuildAreUsed() {
        val old = "<metadata><versioning><snapshot><timestamp>20240101.000000</timestamp><buildNumber>7</buildNumber></snapshot></versioning></metadata>"
        assertEquals("g/a/2.0-SNAPSHOT/a-2.0-20240101.000000-7.aar", MavenSnapshots.remoteRel("g/a/2.0-SNAPSHOT/a-2.0-SNAPSHOT.aar", old))
    }

    @Test
    fun releasesAndLocalCopiesKeepTheirNames() {
        assertNull(MavenSnapshots.snapshotDir("g/a/2.0/a-2.0.jar"))
        assertNull(MavenSnapshots.remoteRel("g/a/2.0-SNAPSHOT/a-2.0-SNAPSHOT.jar", "<metadata><versioning><snapshot><localCopy>true</localCopy></snapshot></versioning></metadata>"))
        assertEquals("g/a/2.0-SNAPSHOT", MavenSnapshots.snapshotDir("g/a/2.0-SNAPSHOT/a-2.0-SNAPSHOT.jar"))
    }
}
