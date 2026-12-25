/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.instagram.misc.dm

import app.crimera.patches.instagram.misc.settings.settingsPatch
import app.crimera.patches.instagram.utils.Constants.COMPATIBILITY_INSTAGRAM
import app.crimera.patches.instagram.utils.Constants.PATCHES_DESCRIPTOR
import app.crimera.patches.instagram.utils.enableSettings
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.methodCall
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags

private const val KLIPY_DESCRIPTOR = "$PATCHES_DESCRIPTOR/dm/KlipyGif;"
/**
 * The provider that asks Instagram's backend for Giphy results. The DM GIF tab uses this one, and
 * its constructor only names types Instagram does not obfuscate.
 */
private object GiphyMetaProviderFingerprint : Fingerprint(
    name = "<init>",
    parameters = listOf(
        "Lcom/instagram/api/schemas/GiphyRequestSurface;",
        "Lcom/instagram/common/session/UserSession;",
        "Ljava/util/List;",
    ),
    returnType = "V",
)

/**
 * The composer's listener for content committed by the keyboard. The same listener runs the paste
 * path that turns a committed GIF into an uploaded animated message.
 */
private object ComposerPasteListenerFingerprint : Fingerprint(
    filters = listOf(string("unsupportedGifError")),
)

/**
 * Dispatches the actions of the tray item that was tapped, GIFs and stickers alike. Every GIF tap
 * ends here with the action that sends the picked GIF by its Giphy id.
 */
private object TrayActionDispatcherFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    returnType = "V",
    parameters = listOf(
        "Landroid/view/View;",
        "Lcom/instagram/common/session/UserSession;",
        "Ljava/util/List;",
        "Z",
    ),
    filters = listOf(
        methodCall(smali = "Landroid/view/View;->getContext()Landroid/content/Context;"),
        methodCall(smali = "Landroid/view/View;->performHapticFeedback(I)Z"),
    ),
)

/**
 * The provider's response mapper: the response, the source enum, the query, and a list of Giphy
 * items. Its signature is read from the provider instead of being written down here, so every
 * build's obfuscated names work.
 */
private fun giphyResponseMapper(): MutableMethod {
    val classDef = GiphyMetaProviderFingerprint.classDef
    return classDef.methods.firstOrNull { method ->
        method.implementation != null &&
            method.returnType == "Ljava/util/List;" &&
            method.parameterTypes.size >= 3 &&
            method.parameterTypes.last() == "Ljava/lang/String;"
    } ?: throw PatchException("Expected a Giphy response mapper in ${classDef.type}")
}

/**
 * Hooks every provider that maps Giphy responses: the one the DM GIF tab uses and, when the build
 * also asks Giphy directly, that one too. Both share the mapper's signature.
 */
private fun hookGifProviders() {
    val mapper = giphyResponseMapper()
    val queryIndex = mapper.parameterTypes.size

    // The mapper answers to (response, source, query), whatever the build calls its types.
    val injection =
        "invoke-static {p1, p2, p$queryIndex}, " +
            "$KLIPY_DESCRIPTOR->overrideResults(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)V"

    var hooked = 0
    val providers = Fingerprint(
        name = mapper.name,
        parameters = mapper.parameterTypes.map { it.toString() },
        returnType = mapper.returnType.toString(),
    )
    for (match in providers.matchAll()) {
        val method = match.method
        if (method.implementation == null) continue
        method.addInstruction(0, injection)
        hooked++
    }

    if (hooked == 0) {
        mapper.addInstruction(0, injection)
    }
}

/**
 * The same dispatcher without the two view calls: builds differ in how the method reaches the view.
 */
private val TrayActionDispatcherFallback = Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    returnType = "V",
    parameters = listOf(
        "Landroid/view/View;",
        "Lcom/instagram/common/session/UserSession;",
        "Ljava/util/List;",
        "Z",
    ),
)

/**
 * Lets a tapped Klipy GIF leave the tray by the paste path instead of the Giphy id broadcast.
 */
private fun interceptTraySend() {
    val dispatchers = runCatching { listOf(TrayActionDispatcherFingerprint.method) }
        .getOrElse {
            TrayActionDispatcherFallback.matchAll()
                .mapNotNull { match -> match.method.takeIf { it.implementation != null } }
        }
    for (method in dispatchers) {
        method.addInstructions(
            0,
            """
            invoke-static {p3}, $KLIPY_DESCRIPTOR->interceptTraySend(Ljava/lang/Object;)Z
            move-result v0
            if-eqz v0, :original
            return-void
            """.trimIndent(),
            ExternalLabel("original", method.getInstruction(0)),
        )
    }
}

/**
 * Remembers the composer's paste listener, so a Klipy GIF can be committed to it later.
 */
private fun rememberPasteListener() {
    val classDef = ComposerPasteListenerFingerprint.classDef
    val constructors = classDef.methods.filter { it.name == "<init>" }
    if (constructors.isEmpty()) {
        throw PatchException("Expected a constructor in ${classDef.type}")
    }
    for (constructor in constructors) {
        constructor.addInstruction(
            0,
            "invoke-static {p0}, $KLIPY_DESCRIPTOR->rememberPasteListener(Ljava/lang/Object;)V",
        )
    }
}

@Suppress("unused")
val klipyGifsPatch = patch(
    name = "Klipy GIF search",
    description = "Searches Klipy for GIFs in DMs instead of Giphy",
) {
    dependsOn(settingsPatch, sendKeyboardGifsPatch)
    compatibleWith(COMPATIBILITY_INSTAGRAM)

    execute {
        hookGifProviders()

        // The send hooks ride on classes whose shape varies between Instagram builds. A miss there
        // leaves the search working and the send untouched, so it must not fail the patch.
        runCatching { interceptTraySend() }
        runCatching { rememberPasteListener() }

        enableSettings("klipyGifs")
    }
}
