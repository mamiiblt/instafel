/*
 * (c) 2026 Muhammed Ali Bulut, All rights reserved.
 *
 * See LICENSE file in repository root for copy file of license. For copyright
 * notices, technical issues, feedback, or any other related to this code file or
 * project, please contact me via mamii@mamii.dev or other ways.
 */

package instafel.patcher.core.patches.general

import instafel.patcher.core.utils.Log
import instafel.patcher.core.utils.patch.InstafelPatch
import instafel.patcher.core.utils.patch.InstafelTask
import instafel.patcher.core.utils.patch.PInfos
import org.apache.commons.io.FileUtils
import java.io.File

@PInfos.PatchInfo(
    name = "Add App Trigger",
    shortname = "add_app_trigger",
    desc = "This patch must be applied for Instafel Stuffs",
    isSingle = false
)
class AddAppTrigger : InstafelPatch() {

    lateinit var baseActivityFile: File

    override fun initializeTasks() = mutableListOf(

        @PInfos.TaskInfo("Find main activity")
        object : InstafelTask() {
            override fun execute() {
                // The trigger below is gated on this real class, so it must exist
                // in this IG build. Fail loudly here instead of injecting a check
                // against a class that is gone (that would fail dex verification).
                val mainFiles = smaliUtils.getSmaliFilesByName(MAIN_ACTIVITY_PATH)
                if (mainFiles.isEmpty()) {
                    failure("Main activity class not found, patch aborted.")
                } else if (mainFiles.size > 1) {
                    failure("More than one main activity class found, patch aborted.")
                } else {
                    Log.info("Main activity: ${mainFiles[0].name}")
                    success("Main activity found")
                }
            }
        },

        @PInfos.TaskInfo("Find base activity")
        object : InstafelTask() {
            override fun execute() {
                val files = smaliUtils.getSmaliFilesByName(BASE_ACTIVITY_PATH)
                if (files.isEmpty()) {
                    failure("Base activity class not found, patch aborted.")
                } else if (files.size > 1) {
                    failure("More than one base activity class found, patch aborted.")
                } else {
                    baseActivityFile = files[0]
                    Log.info("Selected file: ${baseActivityFile.name}")
                    success("Base activity found")
                }
            }
        },

        @PInfos.TaskInfo("Add trigger to main activity onCreate")
        object : InstafelTask() {
            override fun execute() {
                val fContent = smaliUtils.getSmaliFileContent(baseActivityFile.absolutePath)

                if (fContent.any { it.contains("InitializeInstafel;->triggerCheckUpdates") }) {
                    Log.info("Already patched, skipping...")
                    success("Already patched")
                    return
                }

                // Locate onCreate(Landroid/os/Bundle;)V in the base activity. The main
                // activity does not override onCreate itself, it inherits this one,
                // so this is the hook that runs on every cold start.
                val methodStart = fContent.indexOfFirst {
                    it.trim().startsWith(".method") && it.contains(ON_CREATE_SIG)
                }
                if (methodStart == -1) {
                    failure("onCreate method not found in base activity.")
                    return
                }
                var methodEnd = -1
                for (i in methodStart + 1 until fContent.size) {
                    if (fContent[i].trim() == ".end method") {
                        methodEnd = i
                        break
                    }
                }
                if (methodEnd == -1) {
                    failure("onCreate method has no end in base activity.")
                    return
                }

                // No exception handlers in this method: the injected branch must
                // not land inside a try range.
                if ((methodStart..methodEnd).any { fContent[it].trim().startsWith(".catch") }) {
                    failure("onCreate has exception handlers, patch aborted.")
                    return
                }

                // Exactly one super onCreate call; the trigger goes right after it,
                // once the whole superclass chain has run.
                val superCall = (methodStart..methodEnd).filter {
                    fContent[it].contains("invoke-super") &&
                        fContent[it].contains("->onCreate(Landroid/os/Bundle;)V")
                }
                if (superCall.size != 1) {
                    failure("Expected exactly one super onCreate call, found ${superCall.size}.")
                    return
                }
                val insertAfter = superCall[0]

                // Bump the register count by one and use the freed register for the
                // gate, so no live value is ever clobbered. Accepts both the
                // .registers form (local baksmali) and the .locals form (apktool CI).
                val regLine = (methodStart..insertAfter).firstOrNull {
                    val t = fContent[it].trim()
                    t.startsWith(".registers ") || t.startsWith(".locals ")
                }
                if (regLine == null) {
                    failure("No register directive found in onCreate.")
                    return
                }
                val regParts = fContent[regLine].trim().split(Regex("\\s+"))
                val regCount = regParts.getOrNull(1)?.toIntOrNull()
                if (regCount == null) {
                    failure("Cannot parse register count in onCreate.")
                    return
                }
                val isRegistersForm = fContent[regLine].trim().startsWith(".registers")
                // onCreate(Landroid/os/Bundle;)V has 2 parameter registers (this + Bundle).
                val freeRegister = if (isRegistersForm) regCount - PARAM_COUNT else regCount
                val newRegLine = fContent[regLine].replaceFirst(regCount.toString(), (regCount + 1).toString())

                if ((methodStart..methodEnd).any { fContent[it].trim() == SKIP_LABEL }) {
                    failure("Trigger label already present in onCreate.")
                    return
                }

                val newFileContent = fContent.toMutableList()
                newFileContent[regLine] = newRegLine
                val triggerLines = listOf(
                    "",
                    "    instance-of v$freeRegister, p0, $MAIN_ACTIVITY_TYPE",
                    "    if-eqz v$freeRegister, $SKIP_LABEL",
                    "    invoke-static {p0}, Linstafel/app/utils/InitializeInstafel;->triggerCheckUpdates(Landroid/app/Activity;)V",
                    "",
                    "    invoke-static {p0}, Linstafel/app/utils/InitializeInstafel;->triggerUploadMapping(Landroid/app/Activity;)V",
                    "",
                    "    $SKIP_LABEL"
                )
                var at = insertAfter + 1
                triggerLines.forEach { newFileContent.add(at++, it) }

                FileUtils.writeLines(baseActivityFile, newFileContent)
                success("Trigger injected successfully")
            }
        }
    )

    companion object {
        private const val MAIN_ACTIVITY_PATH = "/com/instagram/mainactivity/InstagramMainActivity.smali"
        private const val MAIN_ACTIVITY_TYPE = "Lcom/instagram/mainactivity/InstagramMainActivity;"
        private const val BASE_ACTIVITY_PATH = "/com/instagram/base/activity/BaseFragmentActivity.smali"
        private const val ON_CREATE_SIG = "onCreate(Landroid/os/Bundle;)V"
        private const val SKIP_LABEL = ":ifl_trigger_skip"
        private const val PARAM_COUNT = 2
    }
}
