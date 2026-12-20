package com.bydassistantng.apps

import android.content.pm.ApplicationInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the Install APK page shows of the apps on the car, and how the car's answers to an uninstall are read. */
class CarAppsTest {
    private fun app(label: String, packageName: String, system: Boolean = false, own: Boolean = false, updatedAt: Long = 1_000) =
        CarApp(packageName, label, "1.0", system, own, updatedAt)

    private val maps = app("Maps", "com.byd.maps", system = true)
    private val radio = app("radio", "com.byd.radio", system = true)
    private val notes = app("Notes", "org.example.notes")
    private val player = app("apple Player", "org.example.player", updatedAt = 5_000)
    private val assistant = app("BYD Assistant NG", "com.bydassistantng", own = true)
    private val all = listOf(maps, radio, notes, player, assistant)

    @Test
    fun onlyWhatTheUserInstalledCanBeUninstalled() {
        assertTrue(notes.removable)
        // Not what came with the car, and not this app from inside itself.
        assertFalse(maps.removable)
        assertFalse(assistant.removable)
        // An app that came with the car is still one after an update of it.
        assertTrue(CarApps.isSystem(ApplicationInfo.FLAG_SYSTEM))
        assertTrue(CarApps.isSystem(ApplicationInfo.FLAG_UPDATED_SYSTEM_APP or ApplicationInfo.FLAG_HAS_CODE))
        assertFalse(CarApps.isSystem(ApplicationInfo.FLAG_HAS_CODE or ApplicationInfo.FLAG_ALLOW_BACKUP))
    }

    @Test
    fun theListIsByNameWhateverTheCapitals() {
        assertEquals(listOf(player, assistant, maps, notes, radio), all.sortedWith(CarApps.ORDER))
        // Two apps of one name stay in one order.
        val twin = app("Notes", "org.example.aaa")
        assertEquals(listOf(twin, notes), listOf(notes, twin).sortedWith(CarApps.ORDER))
    }

    @Test
    fun thePageShowsTheUsersAppsUnlessAskedForEverything() {
        val never = Long.MAX_VALUE
        assertEquals(listOf(player, assistant, notes), CarApps.shown(all, "", includeSystem = false, since = never))
        assertEquals(listOf(player, assistant, maps, notes, radio), CarApps.shown(all, "", includeSystem = true, since = never))
    }

    @Test
    fun aSearchLooksInTheNameAndInThePackage() {
        val never = Long.MAX_VALUE
        assertEquals(listOf(notes), CarApps.shown(all, "  NOTE ", includeSystem = true, since = never))
        // "byd" is in two packages and one name.
        assertEquals(listOf(assistant, maps, radio), CarApps.shown(all, "byd", includeSystem = true, since = never))
        // The choice of tab still counts while searching.
        assertEquals(listOf(assistant), CarApps.shown(all, "byd", includeSystem = false, since = never))
        assertTrue(CarApps.shown(all, "nothing like it", includeSystem = true, since = never).isEmpty())
    }

    @Test
    fun whatArrivedSinceThePageWasOpenedComesFirst() {
        assertTrue(CarApps.isNew(player, since = 5_000))
        assertFalse(CarApps.isNew(notes, since = 5_000))
        val late = app("Zebra", "org.example.zebra", updatedAt = 9_000)
        assertEquals(listOf(player, late, assistant, notes), CarApps.shown(all + late, "", includeSystem = false, since = 2_000))
    }

    @Test
    fun theCarsAnswerToAnUninstallIsRead() {
        assertNull(CarApps.uninstallResult("Success\n"))
        assertEquals("DELETE_FAILED_INTERNAL_ERROR", CarApps.uninstallResult("Failure [DELETE_FAILED_INTERNAL_ERROR]\n"))
        assertEquals("DELETE_FAILED_DEVICE_POLICY_MANAGER", CarApps.uninstallResult("Failure [DELETE_FAILED_DEVICE_POLICY_MANAGER]"))
        // A word that only has "Success" in it is not one.
        assertEquals("Unsuccessful: Success was not had", CarApps.uninstallResult("Unsuccessful: Success was not had"))
        assertEquals("no answer", CarApps.uninstallResult("  \n"))
        assertEquals(80, CarApps.uninstallResult("x".repeat(500))!!.length)
    }

    @Test
    fun onlyAPackagesNameGoesIntoACommand() {
        assertTrue(CarApps.isPackageName("net.almajed.cloudsim"))
        assertTrue(CarApps.isPackageName("com.example.app_2.Beta"))
        for (bad in listOf("", "app", "com.example.app; rm -rf /", "com.example.app && reboot", "com.example.\$(id)", "com..app", ".com.app", "com.app.", "com.1app", "com.example.app x", "a.b\n", "a." + "b".repeat(300))) {
            assertFalse(bad, CarApps.isPackageName(bad))
        }
    }

    // ── The passenger screen ────────────────────────────────────────────────────────────────────────────────

    private val users = "Users:\n\tUserInfo{0:Driver:c13} running\n\tUserInfo{999:Passenger:1030} running\n"

    private fun answer(users: String, said: String, packages: String) = "$users@@part@@\n$said\n@@part@@\n$packages"

    @Test
    fun theRequestIsForThePassengerScreensUserAndReadsBackWhatItHas() {
        val command = CarApps.passengerCommand("org.example.notes")
        assertTrue(command.contains("pm list users"))
        assertTrue(command.contains("pm install-existing --user 999 org.example.notes"))
        assertTrue(command.contains("pm list packages --user 999 org.example.notes"))
    }

    @Test
    fun anAppCountsAsEnabledOnceThePassengerScreensUserHasIt() {
        val said = "Package org.example.notes installed for user: 999"
        assertEquals(
            CarApps.Passenger.Enabled,
            CarApps.passengerResult(answer(users, said, "package:org.example.notes\n"), "org.example.notes"),
        )
        // The request says "installed" also when the car did not do it: then it is not enabled.
        val refused = CarApps.passengerResult(answer(users, said, ""), "org.example.notes")
        assertEquals(CarApps.Passenger.Failed(CarApps.Reason.REJECTED, said), refused)
        // Another package whose name only begins the same is not this one.
        val other = CarApps.passengerResult(answer(users, said, "package:org.example.notes.pro\n"), "org.example.notes")
        assertTrue(other is CarApps.Passenger.Failed)
    }

    @Test
    fun aCarWithoutASecondUserHasNoPassengerScreen() {
        val alone = "Users:\n\tUserInfo{0:Owner:c13} running\n"
        val output = answer(alone, "java.lang.SecurityException: no such user", "")
        assertEquals(CarApps.Passenger.NoPassengerScreen, CarApps.passengerResult(output, "org.example.notes"))
        // A user 9990, or a tenth one, is not the passenger screen's.
        val others = "Users:\n\tUserInfo{0:Owner:c13} running\n\tUserInfo{9990:Guest:404}\n\tUserInfo{10:Work:30}\n"
        assertEquals(CarApps.Passenger.NoPassengerScreen, CarApps.passengerResult(answer(others, "", ""), "org.example.notes"))
    }

    @Test
    fun anAnswerThatIsNotTheThreePartsIsARefusal() {
        val cut = CarApps.passengerResult("error: closed", "org.example.notes")
        assertEquals(CarApps.Passenger.Failed(CarApps.Reason.REJECTED, "error: closed"), cut)
        assertEquals(CarApps.Passenger.Failed(CarApps.Reason.REJECTED, "no answer"), CarApps.passengerResult("", "org.example.notes"))
    }
}
