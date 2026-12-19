package app.zen.patches

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import org.w3c.dom.Element
import java.util.logging.Logger

private const val TV_MODE = "Lapp/zen/extension/tv/TvMode;"
private const val EXTENSION_PACKAGE = "Lapp/zen/extension/"
private const val APPLICATION = "Lcom/yandex/zen/ZenApp;"
private const val MAIN_ACTIVITY = "com.yandex.zen.ZenMainActivity"
private const val DIALOG = "Landroid/app/Dialog;"
private const val ACTIVITY = "Landroid/app/Activity;"
private const val BANNER = "zen_tv_banner"

@Suppress("unused")
val tvModePatch = patch(
    name = "TV mode",
    description = "Адаптация для Android TV: управление пультом вместо курсора. Рамка вокруг элемента в фокусе " +
        "(карточки, кнопки, вкладки, элементы Compose), прокрутка лент, статей и «Роликов» стрелками, " +
        "переход на нижнюю панель вкладок стрелкой влево, ОК работает и на элементах, которые понимают только касания. " +
        "Значок и баннер в лаунчере Android TV, без принудительной портретной ориентации на телевизоре.",
    default = false,
) {
    compatibleWith(ZEN_COMPATIBILITY)
    extendWith("extensions/extension.mpe")

    execute {
        val logger = Logger.getLogger("ZenTvMode")

        // 1. Манифест: значок в лаунчере Android TV, баннер, приложение не требует сенсорного экрана.
        addTvManifestEntries()

        // 2. ZenApp.onCreate → TvMode.install(app): рамка фокуса и кнопки пульта во всех активити.
        val app = mutableClassDefBy(APPLICATION)
        val onCreate = app.methods.firstOrNull { it.name == "onCreate" && it.parameterTypes.isEmpty() && it.implementation != null }
            ?: fail("ZenApp.onCreate not found")
        onCreate.addInstructions(0, "invoke-static/range {p0 .. p0}, $TV_MODE->install(Landroid/app/Application;)V")

        // 3. Диалоги (в т.ч. нижние панели и диалоги Compose): Dialog.onStart → TvMode.onDialogStart.
        val dialogs = ArrayList<String>()
        val orientationCallers = ArrayList<String>()
        classDefForEach { classDef ->
            if (classDef.type.startsWith(EXTENSION_PACKAGE)) return@classDefForEach
            if (classDef.superclass == DIALOG) dialogs += classDef.type
            if (classDef.methods.any { method -> method.implementation?.instructions?.any(::isOrientationCall) == true }) {
                orientationCallers += classDef.type
            }
        }
        dialogs.forEach { type ->
            val clazz = mutableClassDefBy(type)
            val onStart = clazz.methods.firstOrNull { it.name == "onStart" && it.parameterTypes.isEmpty() && it.returnType == "V" }
            if (onStart != null) {
                if (onStart.implementation == null) return@forEach
                onStart.addInstructions(0, "invoke-static/range {p0 .. p0}, $TV_MODE->onDialogStart(Landroid/app/Dialog;)V")
            } else {
                clazz.methods.add(
                    ImmutableMethod(
                        type, "onStart", emptyList(), "V", AccessFlags.PUBLIC.value,
                        null, null, MutableMethodImplementation(1),
                    ).toMutable().apply {
                        addInstructions(
                            0,
                            """
                                invoke-super {p0}, $DIALOG->onStart()V
                                invoke-static {p0}, $TV_MODE->onDialogStart(Landroid/app/Dialog;)V
                                return-void
                            """,
                        )
                    },
                )
            }
        }

        // 4. Activity.setRequestedOrientation → TvMode.setRequestedOrientation (на телевизоре без портрета).
        var orientationCalls = 0
        orientationCallers.forEach { type ->
            mutableClassDefBy(type).methods.forEach { method ->
                val instructions = method.implementation?.instructions ?: return@forEach
                instructions.toList().forEachIndexed { index, instruction ->
                    if (!isOrientationCall(instruction)) return@forEachIndexed
                    val target = "$TV_MODE->setRequestedOrientation(${ACTIVITY}I)V"
                    val replacement = when (instruction) {
                        is FiveRegisterInstruction ->
                            "invoke-static {v${instruction.registerC}, v${instruction.registerD}}, $target"
                        is RegisterRangeInstruction ->
                            "invoke-static/range {v${instruction.startRegister} .. v${instruction.startRegister + 1}}, $target"
                        else -> return@forEachIndexed
                    }
                    method.replaceInstruction(index, replacement)
                    orientationCalls++
                }
            }
        }

        logger.info("TV mode: hooked ${dialogs.size} dialog classes and $orientationCalls orientation calls")
    }
}

private fun isOrientationCall(instruction: com.android.tools.smali.dexlib2.iface.instruction.Instruction): Boolean {
    if (instruction.opcode != Opcode.INVOKE_VIRTUAL && instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE) return false
    val ref = instruction.getReference<MethodReference>() ?: return false
    return ref.definingClass == ACTIVITY && ref.name == "setRequestedOrientation" &&
        ref.parameterTypes.map { it.toString() } == listOf("I") && ref.returnType == "V"
}

/** LEANBACK_LAUNCHER у главной активити, баннер 320×180, uses-feature для телевизора. */
private fun addTvManifestEntries() {
    val banner = resourceFile("res/drawable-xhdpi/$BANNER.png")
    banner.parentFile.mkdirs()
    val bytes = object {}.javaClass.getResourceAsStream("/tv/$BANNER.png")?.use { it.readBytes() }
        ?: fail("TV banner resource is missing")
    banner.writeBytes(bytes)

    document("AndroidManifest.xml").use { document ->
        val manifest = document.documentElement
        val application = document.getElementsByTagName("application").item(0) as Element
        application.setAttribute("android:banner", "@drawable/$BANNER")

        // Приложение не требует сенсорного экрана; поддерживает Android TV.
        val features = document.getElementsByTagName("uses-feature")
        val existing = (0 until features.length).map { features.item(it) as Element }
        fun feature(name: String) {
            val element = existing.firstOrNull { it.getAttribute("android:name") == name }
                ?: document.createElement("uses-feature").also {
                    it.setAttribute("android:name", name)
                    manifest.insertBefore(it, application)
                }
            element.setAttribute("android:required", "false")
        }
        feature("android.hardware.touchscreen")
        feature("android.software.leanback")

        // Значок в лаунчере Android TV.
        val activities = document.getElementsByTagName("activity")
        val main = (0 until activities.length).map { activities.item(it) as Element }
            .firstOrNull { it.getAttribute("android:name") == MAIN_ACTIVITY }
            ?: fail("$MAIN_ACTIVITY not found in the manifest")
        main.setAttribute("android:banner", "@drawable/$BANNER")
        val filters = main.getElementsByTagName("intent-filter")
        val launcherFilter = (0 until filters.length).map { filters.item(it) as Element }.firstOrNull { filter ->
            val categories = filter.getElementsByTagName("category")
            (0 until categories.length).any {
                (categories.item(it) as Element).getAttribute("android:name") == "android.intent.category.LAUNCHER"
            }
        } ?: fail("Launcher intent filter not found")
        val leanback = document.createElement("category")
        leanback.setAttribute("android:name", "android.intent.category.LEANBACK_LAUNCHER")
        launcherFilter.appendChild(leanback)
    }
}
