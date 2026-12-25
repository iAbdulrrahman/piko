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
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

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
 * The class that builds the request against api.giphy.com. Some builds keep the response mapper
 * there too, some do not, so it only widens the search for the parser classes.
 */
private object GiphyHostFingerprint : Fingerprint(
    filters = listOf(string("api.giphy.com")),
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
 * The provider's response mapper: the response, the source enum, the query, and Giphy items. It is
 * declared by the provider or by a superclass of it; the signature found is then used to hook
 * every provider that implements it.
 */
private fun giphyResponseMapper(): Method {
    val providerType = GiphyMetaProviderFingerprint.classDef.type
    var current: String? = providerType
    repeat(6) {
        val classDef = classDefOrNull(current ?: return@repeat) ?: return@repeat
        classDef.methods.firstOrNull { method ->
            method.returnType == "Ljava/util/List;" &&
                method.parameterTypes.size >= 3 &&
                method.parameterTypes.last() == "Ljava/lang/String;"
        }?.let { return it }
        current = classDef.superclass
    }
    throw PatchException("Expected a Giphy response mapper in $providerType")
}

// ---------------------------------------------------------------------------------------------
// Class names the extension needs. Every one of them is obfuscated differently between Instagram
// builds, so they are read out of the app here and handed over as one string.
// ---------------------------------------------------------------------------------------------

private fun Method.references(): List<Any> =
    implementation?.instructions?.mapNotNull { (it as? ReferenceInstruction)?.reference } ?: emptyList()

private fun classDefOrNull(type: String) = runCatching { classDefBy(type) }.getOrNull()

/** The Giphy response parser method, declared by the parser itself or one of its superclasses. */
private fun parseFromJsonMethod(type: String): Method? {
    var current: String? = type
    repeat(6) {
        val classDef = classDefOrNull(current ?: return null) ?: return null
        classDef.methods.firstOrNull { method ->
            method.name == "parseFromJsonParser" && method.parameterTypes.size == 1
        }?.let { return it }
        current = classDef.superclass
    }
    return null
}

private fun isParserType(type: String) = parseFromJsonMethod(type) != null

/** Classes worth scanning for the parser singleton: the provider and what it calls. */
private fun parserSearchScope(): List<String> {
    val types = LinkedHashSet<String>()
    // The class that asks api.giphy.com hands Instagram's Giphy-format parser to its request.
    runCatching { types += GiphyHostFingerprint.classDef.type }
    val provider = GiphyMetaProviderFingerprint.classDef
    types += provider.type
    for (method in provider.methods) {
        for (ref in method.references()) {
            if (ref is MethodReference && ref.definingClass != provider.type) types += ref.definingClass
        }
    }
    return types.toList()
}

/** The static field holding the Giphy response parser singleton, as class to field name. */
private fun parserSingleton(): Pair<String, String>? {
    for (type in parserSearchScope()) {
        val classDef = classDefOrNull(type) ?: continue
        for (method in classDef.methods) {
            for (ref in method.references()) {
                if (ref !is FieldReference) continue
                if (!isParserType(ref.type)) continue
                return ref.definingClass to ref.name
            }
        }
    }
    return null
}

/** A static method that turns a JSON string into the reader the parser expects. */
private fun readerFactory(readerType: String): Pair<String, String>? {
    val matches = runCatching {
        Fingerprint(returnType = readerType, parameters = listOf("Ljava/lang/String;")).matchAll()
    }.getOrNull()?.filter { it.method.implementation != null } ?: return null

    val advancing = matches.firstOrNull { match ->
        match.method.references().any { it is MethodReference && it.name == "A0x" }
    }
    val chosen = advancing ?: matches.firstOrNull() ?: return null
    return chosen.method.definingClass to chosen.method.name
}

/** The two wrapper classes the paste path builds around an InputContentInfo. */
private fun pasteClasses(): Pair<String, String>? {
    val listener = ComposerPasteListenerFingerprint.classDef
    val contentMethod = listener.methods.firstOrNull { method ->
        method.parameterTypes.size == 1 && method.returnType == "Z"
    } ?: return null
    val wrapper = contentMethod.parameterTypes.first().toString()

    val decodeTask = contentMethod.references()
        .filterIsInstance<MethodReference>()
        .map { it.definingClass }
        .mapNotNull { classDefOrNull(it) }
        .firstOrNull { classDef -> classDef.fields.any { it.type == wrapper } }
        ?: return null

    for (method in decodeTask.methods) {
        for (ref in method.references()) {
            if (ref !is FieldReference) continue
            if (ref.type != "Landroid/view/inputmethod/InputContentInfo;") continue
            return ref.definingClass to wrapper
        }
    }
    return null
}

private fun buildConfig(): String {
    val parser = parserSingleton()
    val readerType = parser?.let { parseFromJsonMethod(it.first)?.parameterTypes?.first()?.toString() }
    val reader = readerType?.let { readerFactory(it) }
    val paste = pasteClasses()

    val parts = listOf(
        reader?.first, reader?.second,
        parser?.first, parser?.second,
        paste?.first, paste?.second,
    )
    return parts.joinToString("|") { it ?: "" }
}

/**
 * Hooks every provider that maps Giphy responses: the one the DM GIF tab uses and, when the build
 * also asks Giphy directly, that one too. Both share the mapper's signature.
 */
private fun hookGifProviders() {
    val mapper = giphyResponseMapper()
    val queryIndex = mapper.parameterTypes.size
    val config = buildConfig()

    // The mapper answers to (response, source, query), whatever the build calls its types.
    val injection = buildString {
        append("const-string v0, \"").append(config).append("\"\n")
        append("invoke-static {v0}, ").append(KLIPY_DESCRIPTOR)
            .append("->configure(Ljava/lang/String;)V\n")
        append("invoke-static {p1, p2, p$queryIndex}, ").append(KLIPY_DESCRIPTOR)
            .append("->overrideResults(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)V")
    }

    var hooked = 0
    val providers = Fingerprint(
        name = mapper.name,
        parameters = mapper.parameterTypes.map { it.toString() },
        returnType = mapper.returnType.toString(),
    )
    for (match in providers.matchAll()) {
        val method = match.method
        if (method.implementation == null) continue
        method.addInstructions(0, injection)
        hooked++
    }

    if (hooked == 0) {
        val mutable = mapper as? MutableMethod
            ?: throw PatchException("No Giphy provider to hook")
        mutable.addInstructions(0, injection)
    }
}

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
