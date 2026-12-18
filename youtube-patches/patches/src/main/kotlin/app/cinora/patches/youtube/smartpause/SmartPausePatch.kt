package app.cinora.patches.youtube.smartpause

import app.cinora.patches.youtube.shared.Constants.COMPATIBILITY_YOUTUBE
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml
import com.android.tools.smali.dexlib2.util.MethodUtil

private const val EXTENSION_CLASS = "Lapp/cinora/extension/SmartPause;"

/** The Application class of YouTube, declared in its manifest. */
private const val YOUTUBE_APPLICATION_CLASS_TYPE =
    "Lcom/google/android/apps/youtube/app/YouTubeTikTokRoot_Application;"

private const val CAMERA_PERMISSION = "android.permission.CAMERA"

@Suppress("unused")
val smartPausePatch = patch(
    name = "Smart pause",
    description = "Pauses the video when the front camera does not see your face, " +
        "and resumes it when you look back. The camera is used only while a video is playing " +
        "and nothing is recorded or saved. To turn it off, remove the camera permission of the app.",
    default = true
) {
    compatibleWith(COMPATIBILITY_YOUTUBE)

    extendWith("extensions/extension.mpe")

    execute {
        // Ask for the camera. The app does not declare this permission itself.
        resourceXml("AndroidManifest.xml").use { manifest ->
            if (manifest.elements("uses-permission").none {
                    it.attribute("android:name") == CAMERA_PERMISSION
                }
            ) {
                manifest.root.appendChild("uses-permission") {
                    setAttribute("android:name", CAMERA_PERMISSION)
                }
            }
        }

        // Start the extension when the app starts. The onCreate method may be declared
        // by a superclass of the Application class, so walk up until it is found.
        var type: String? = YOUTUBE_APPLICATION_CLASS_TYPE
        while (type != null) {
            val classDef = classDefByOrNull(type)
                ?: throw PatchException("Could not find the Application onCreate method")
            val onCreate = classDef.methods.firstOrNull {
                it.name == "onCreate" && it.parameterTypes.isEmpty() && it.returnType == "V"
            }
            if (onCreate != null) {
                mutableClassDefBy(classDef).methods.first {
                    MethodUtil.methodSignaturesMatch(it, onCreate)
                }.addInstruction(
                    0,
                    "invoke-static { p0 }, $EXTENSION_CLASS->init(Landroid/app/Application;)V"
                )
                return@execute
            }
            type = classDef.superclass
        }
        throw PatchException("Could not find the Application onCreate method")
    }
}
