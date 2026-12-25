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
private const val OVERRIDE_INJECTION =
    "invoke-static {p1, p2, p3}, $KLIPY_DESCRIPTOR->overrideResults(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)V"

/**
 * The provider that asks Giphy directly: its request builder is the only place holding the Giphy
 * host.
 */
private object GiphyDirectProviderFingerprint : Fingerprint(
    filters = listOf(string("api.giphy.com")),
)

/**
 * The provider that asks Instagram's backend for Giphy results. The DM GIF tab uses this one.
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
 * The provider's response mapper. Every provider exposes the same one: the response, the source
 * enum, the query, and a list of Giphy items.
 */
private fun giphyResponseMapper(fingerprint: Fingerprint): MutableMethod {
    val classDef = fingerprint.classDef
    return classDef.methods.firstOrNull { method ->
        method.parameterTypes.size == 3 &&
            method.returnType == "Ljava/util/List;" &&
            method.parameterTypes[2] == "Ljava/lang/String;"
    } ?: throw PatchException("Expected a Giphy response mapper in ${classDef.type}")
}

/**
 * Lets a tapped Klipy GIF leave the tray by the paste path instead of the Giphy id broadcast.
 */
private fun interceptTraySend() {
    val method = TrayActionDispatcherFingerprint.method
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
        giphyResponseMapper(GiphyDirectProviderFingerprint).addInstruction(0, OVERRIDE_INJECTION)
        giphyResponseMapper(GiphyMetaProviderFingerprint).addInstruction(0, OVERRIDE_INJECTION)

        interceptTraySend()
        rememberPasteListener()

        enableSettings("klipyGifs")
    }
}
