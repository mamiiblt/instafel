/*
 * (c) 2026 Muhammed Ali Bulut, All rights reserved.
 *
 * See LICENSE file in repository root for copy file of license. For copyright
 * notices, technical issues, feedback, or any other related to this code file or
 * project, please contact me via mamii@mamii.dev or other ways.
 */

package instafel.patcher.core.patches

import instafel.patcher.core.source.SmaliParser
import instafel.patcher.core.utils.Log
import instafel.patcher.core.utils.SearchUtils
import instafel.patcher.core.utils.modals.FileSearchResult
import instafel.patcher.core.utils.modals.LineData
import instafel.patcher.core.utils.patch.InstafelPatch
import instafel.patcher.core.utils.patch.InstafelTask
import instafel.patcher.core.utils.patch.PInfos
import kotlinx.coroutines.runBlocking
import org.apache.commons.io.FileUtils
import java.io.File

@PInfos.PatchInfo(
    name = "Remove Snooze Warning",
    shortname = "remove_snooze_warning",
    desc = "You remove build exp warning fragment with this patch",
    isSingle = true
)
class RemoveSnoozeWarning: InstafelPatch() {

    lateinit var callerClass: File

    // The "days since install" value is computed as (now - timestamp) /
    // 86400000 (milliseconds per day), then converted long -> int.
    // The ms-per-day constant 0x5265c00 is the stable fingerprint of that
    // computation: it is a physical constant, not an obfuscated name, so it
    // survives IG renames and refactors. The days conversion is the single
    // long-to-int in the file that sits just below a div-long by that
    // constant.
    private fun findDaysLongToInt(fContent: List<String>): LineData? {
        val matches = mutableListOf<LineData>()
        for (i in fContent.indices) {
            if (!fContent[i].contains("long-to-int")) continue
            var sawDivLong = false
            var sawDayConstant = false
            for (j in (i - 1) downTo maxOf(0, i - 10)) {
                if (fContent[j].contains("div-long")) sawDivLong = true
                if (fContent[j].contains("0x5265c00")) sawDayConstant = true
            }
            if (sawDivLong && sawDayConstant) {
                matches.add(LineData(i, fContent[i]))
            }
        }
        return matches.singleOrNull()
    }

    private fun hasDaysComputation(file: File): Boolean {
        return try {
            findDaysLongToInt(smaliUtils.getSmaliFileContent(file.absolutePath)) != null
        } catch (e: Exception) {
            false
        }
    }

    override fun initializeTasks() = mutableListOf(
        @PInfos.TaskInfo("Find caller file")
        object: InstafelTask() {
            override fun execute() {
                // .152+ fix: IG refactored the lockout holder (03Jz). It is
                // no longer built by one big invoke-direct/range constructor
                // call, so the old cord (invoke-direct/range + the API class)
                // matches ZERO files on .152+ and the patch aborted.
                // Instead find the file that CONSTRUCTS the
                // DogfoodingEligibilityApi itself: that is the provider file
                // that also computes the days value, on every version
                // (.143 builds it in 07v4, .157 in 08Yz).
                val candidates = when (val result = runBlocking {
                    SearchUtils.getFileContainsAllCords(smaliUtils,
                        listOf(
                            listOf("invoke-direct", "Lcom/instagram/release/lockout/DogfoodingEligibilityApi;-><init>"),
                        ))
                }) {
                    is FileSearchResult.Success -> listOf(result.file)
                    is FileSearchResult.NotFound -> result.matchedFiles
                }
                if (candidates.isEmpty()) {
                    failure("Patch aborted because no any classes found.")
                }
                // Tie-break: keep only files that also hold the days
                // computation (div-long by ms-per-day + long-to-int). The
                // true provider has it; a spurious constructor call does not.
                val providers = candidates.filter { hasDaysComputation(it) }
                if (providers.size != 1) {
                    failure("Patch aborted because no any classes found.")
                }
                callerClass = providers[0]
                success("DogfoodingEligibilityApi caller class found successfully")
            }
        },
        @PInfos.TaskInfo("Set check days duration to 0 for bypass it")
        object: InstafelTask() {
            override fun execute() {
                val fContent = smaliUtils.getSmaliFileContent(callerClass.absolutePath).toMutableList()

                val daysLine = findDaysLongToInt(fContent)
                    ?: return failure("long-to-int conversation caller couldn't found.")

                val regex = Regex("""long-to-int\s+(v\d+)""")
                val match = regex.find(daysLine.content)
                val registerName = match?.groups?.get(1)?.value

                val convertedValue = "    const/4 ${registerName}, 0x0"
                Log.info("Day duration converted from '${daysLine.content.trim()}' to '${convertedValue.trim()}'")
                fContent[daysLine.num] = convertedValue
                FileUtils.writeLines(callerClass, fContent)
                success("Time duration successfully set to 0")
            }
        },
    )
}
