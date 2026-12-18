package app.bensonheimer.patches.schoolplanner

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.string
import app.morphe.patcher.util.returnEarly

@Suppress("unused")
val hideRatingPromptPatch = patch(
    name = "Hide rating prompt",
    description = "Stops School Planner from asking you to rate the app on Google Play.",
    default = true
) {
    compatibleWith(schoolPlanner)
    execute {
        Fingerprint(
            definingClass = "Lxk/e;",
            parameters = listOf("Landroid/content/Context;"),
            returnType = "V",
            filters = listOf(
                string("apprater"),
                string("dontshowagain"),
                string("launch_count"),
                string("date_firstlaunch"),
                methodCall("Lxk/e;", "e", returnType = "V")
            )
        ).match().method.returnEarly()
    }
}

@Suppress("unused")
val hideApplePromotionPatch = patch(
    name = "Hide iOS and Mac promotion",
    description = "Removes the Get on iOS & Mac entry from the navigation drawer.",
    default = true
) {
    compatibleWith(schoolPlanner)
    execute { drawerItem("J").removeDrawerItem() } // APPLE
}

private fun setFirebaseFlag(name: String, value: Boolean) {
    resourceXml("AndroidManifest.xml").use { manifest ->
        val application = manifest.root.children("application").single()
        val flag = application.children("meta-data").firstOrNull { it.attribute("android:name") == name }
            ?: application.appendChild("meta-data") { setAttribute("android:name", name) }
        flag.setAttribute("android:value", value.toString())
    }
}

@Suppress("unused")
val disableFirebaseAnalyticsPatch = patch(
    name = "Disable Firebase Analytics",
    description = "Deactivates Firebase Analytics collection in School Planner.",
    default = false
) {
    compatibleWith(schoolPlanner)
    execute { setFirebaseFlag("firebase_analytics_collection_deactivated", true) }
}

@Suppress("unused")
val disableAutomaticCrashReportsPatch = patch(
    name = "Disable automatic crash reports",
    description = "Turns off automatic Firebase Crashlytics uploads. Crash reports may still be stored locally.",
    default = false
) {
    compatibleWith(schoolPlanner)
    execute { setFirebaseFlag("firebase_crashlytics_collection_enabled", false) }
}
