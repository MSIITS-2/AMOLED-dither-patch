package app.dither

import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction3rc
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val CODEC = "Landroid/media/MediaCodec;"
private const val EXT = "Lapp/dither/Dither;"

// Original framework call -> our static replacement.
private val HOOKS = mapOf(
    "$CODEC->configure(Landroid/media/MediaFormat;Landroid/view/Surface;Landroid/media/MediaCrypto;I)V" to
        "$EXT->configure(${CODEC}Landroid/media/MediaFormat;Landroid/view/Surface;Landroid/media/MediaCrypto;I)V",
    "$CODEC->setOutputSurface(Landroid/view/Surface;)V" to
        "$EXT->setOutputSurface(${CODEC}Landroid/view/Surface;)V",
    "$CODEC->release()V" to "$EXT->release($CODEC)V",
)

private fun hookFor(instruction: Any): String? {
    val ref = (instruction as? ReferenceInstruction)?.reference as? MethodReference ?: return null
    if (ref.definingClass != CODEC) return null
    val params = ref.parameterTypes.joinToString("")
    return HOOKS["$CODEC->${ref.name}($params)${ref.returnType}"]
}

@Suppress("unused")
val ditherVideoPatch = patch(
    name = "AMOLED dither video",
    description = "Plays videos through an ordered-dithering filter with true blacks.",
    default = true,
) {
    compatibleWith(
        Compatibility(
            name = "YouTube",
            packageName = "com.google.android.youtube",
            apkFileType = ApkFileType.APK_REQUIRED,
            appIconColor = 0xFF0033,
            targets = listOf(AppTarget(version = "21.35.448", minSdk = 29)),
        )
    )
    extendWith("extensions/extension.mpe")

    execute {
        val targets = mutableListOf<com.android.tools.smali.dexlib2.iface.ClassDef>()
        classDefForEach { c ->
            // Skip our own class, or it would call itself forever.
            if (c.type.startsWith("Lapp/dither/")) return@classDefForEach
            if (c.methods.any { m -> m.implementation?.instructions?.any { hookFor(it) != null } == true }) {
                targets += c
            }
        }
        check(targets.isNotEmpty()) { "No MediaCodec calls found" }

        targets.forEach { c ->
            mutableClassDefBy(c).methods.forEach { method ->
                val code = method.implementation?.instructions?.toList() ?: return@forEach
                code.forEachIndexed { i, ins ->
                    val hook = hookFor(ins) ?: return@forEachIndexed
                    val smali = when (ins) {
                        is Instruction35c -> {
                            val regs = listOf(ins.registerC, ins.registerD, ins.registerE, ins.registerF, ins.registerG)
                                .take(ins.registerCount).joinToString { "v$it" }
                            "invoke-static { $regs }, $hook"
                        }
                        is Instruction3rc ->
                            "invoke-static/range { v${ins.startRegister} .. v${ins.startRegister + ins.registerCount - 1} }, $hook"
                        else -> return@forEachIndexed
                    }
                    method.replaceInstruction(i, smali)
                }
            }
        }
    }
}
