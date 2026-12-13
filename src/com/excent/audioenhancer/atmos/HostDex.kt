package com.excent.audioenhancer.atmos

import java.io.File
import java.util.zip.ZipFile

/** One declared method or constructor of a host class, by JVM type names. */
internal class HostMethod(
    val name: String,
    val returnType: String,
    val parameterTypes: List<String>,
    val isStatic: Boolean,
    val isPublic: Boolean,
    val isConstructor: Boolean,
)

/** One host class: name, supertypes and declared members (members are read on first use). */
internal class HostClass internal constructor(
    val name: String,
    val superclass: String?,
    /** Direct interfaces, JVM names. */
    val interfaces: List<String>,
    /** An interface or an abstract class: its methods have no body to hook. */
    val isAbstract: Boolean,
    private val readMembers: () -> List<HostMethod>,
) {
    private lateinit var index: HostDexIndex

    val methods: List<HostMethod> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { readMembers() }

    /** True when this type implements [interfaceName], directly or through any supertype. */
    fun implementsInterface(interfaceName: String): Boolean = index.inheritsFrom(this, interfaceName)

    /** True when this type extends [className], directly or indirectly (itself excluded). */
    fun extendsClass(className: String): Boolean = index.isSubclassOf(this, className)

    /**
     * This class's public `handleMessage(int, Object)`, where a renderer receives its volume
     * (`C.MSG_SET_VOLUME`). Null when the class only inherits it: the hook on the superclass
     * then covers it. Primitive parameters are DEX descriptors.
     */
    val messageHandler: HostMethod?
        get() = methods.firstOrNull {
            it.isPublic && !it.isStatic && !it.isConstructor && it.name == "handleMessage" &&
                it.parameterTypes == listOf("I", "java.lang.Object")
        }

    internal fun bind(owner: HostDexIndex) {
        index = owner
    }
}

/**
 * Structural index of the host's classes: names, supertypes and method shapes.
 *
 * The Atmos module refuses to name obfuscated classes, so everything it hooks in
 * `com.apple.android.music` is looked up by shape here: the audio renderers and
 * sinks by their library supertypes, the dependency facade by its accessors.
 * Only the DEX tables are read; nothing is executed or reflected.
 */
internal class HostDexIndex private constructor(private val classes: Map<String, HostClass>) {
    val classCount: Int get() = classes.size

    fun clazz(name: String): HostClass? = classes[name]

    /** Classes implementing [interfaceName], directly or through a supertype, interfaces included. */
    fun implementationsOf(interfaceName: String): List<HostClass> = classes.values.filter { it.implementsInterface(interfaceName) }

    /** [implementationsOf] without interfaces and abstract classes: the types that can be hooked. */
    fun hookableImplementationsOf(interfaceName: String): List<HostClass> = implementationsOf(interfaceName).filterNot { it.isAbstract }

    /** Classes extending [className], directly or indirectly. */
    fun subclassesOf(className: String): List<HostClass> = classes.values.filter { it.extendsClass(className) }

    /**
     * The host's audio renderers: non-abstract subclasses of [rendererBase] that are a
     * [clockInterface], because only an audio renderer is the media clock of its player.
     * Apple Music 7.1.0-beta (1629) has three; each declares [HostClass.messageHandler].
     */
    fun audioRenderers(rendererBase: String, clockInterface: String): List<HostClass> =
        subclassesOf(rendererBase).filter { it.implementsInterface(clockInterface) && !it.isAbstract }

    /** True when [type] or any of its supertypes declares [target] among its interfaces. */
    internal fun inheritsFrom(type: HostClass, target: String): Boolean {
        val pending = ArrayDeque<String>().apply { add(type.name) }
        val seen = HashSet<String>()
        while (pending.isNotEmpty()) {
            val current = classes[pending.removeFirst()] ?: continue
            if (!seen.add(current.name)) continue
            for (parent in current.interfaces) {
                if (parent == target) return true
                pending.addLast(parent)
            }
            current.superclass?.let(pending::addLast)
        }
        return false
    }

    /** True when [target] is a (possibly indirect) superclass of [type]. */
    internal fun isSubclassOf(type: HostClass, target: String): Boolean {
        var current = type.superclass
        val seen = HashSet<String>()
        while (current != null && seen.add(current)) {
            if (current == target) return true
            current = classes[current]?.superclass
        }
        return false
    }

    /**
     * The dependency facade: the class with the most public zero-argument methods whose
     * return types are distinct named `*StoreInterface` types. Apple Music 7.1.0-beta (1629)
     * has one such class, with seven accessors.
     */
    fun findStoreFacade(): HostClass? = classes.values
        .map { it to storeAccessorCount(it) }
        .filter { it.second >= MIN_STORE_ACCESSORS }
        .maxByOrNull { it.second }
        ?.first

    /** The public static zero-argument methods returning [facadeName], with their owners. */
    fun staticFactories(facadeName: String): List<Pair<HostClass, HostMethod>> = classes.values
        .flatMap { type -> type.methods.filter { isFactory(it, facadeName) }.map { type to it } }

    private fun isFactory(method: HostMethod, facadeName: String): Boolean =
        method.isStatic && method.isPublic && !method.isConstructor && method.parameterTypes.isEmpty() && method.returnType == facadeName

    /** The facade's public zero-argument accessors returning the named store interface [returnType]. */
    fun accessors(facade: HostClass, returnType: String): List<HostMethod> = facade.methods.filter {
        it.isPublic && !it.isStatic && !it.isConstructor && it.parameterTypes.isEmpty() && it.returnType == returnType
    }

    private fun storeAccessorCount(type: HostClass): Int = type.methods
        .filter { it.isPublic && !it.isStatic && !it.isConstructor && it.parameterTypes.isEmpty() && it.returnType.endsWith("StoreInterface") }
        .map { it.returnType }
        .toSet()
        .size

    companion object {
        const val MIN_STORE_ACCESSORS = 3
        private val DEX_ENTRY = Regex("classes\\d*\\.dex")

        /** Every `classes*.dex` of the given APK files; unreadable archives are skipped. */
        fun fromApks(apks: List<File>): HostDexIndex {
            val dexes = ArrayList<ByteArray>()
            for (apk in apks) {
                if (!apk.isFile) continue
                runCatching {
                    ZipFile(apk).use { zip ->
                        val entries = zip.entries().asSequence().filter { DEX_ENTRY.matches(it.name) }.toList()
                        for (entry in entries.sortedBy { dexOrder(it.name) }) {
                            zip.getInputStream(entry).use { dexes += it.readBytes() }
                        }
                    }
                }
            }
            return read(dexes)
        }

        private fun dexOrder(name: String): Int = name.removePrefix("classes").removeSuffix(".dex").ifEmpty { "0" }.toInt()

        /** Indexes the class definitions of DEX images; images that are not DEX are skipped. */
        fun read(dexes: List<ByteArray>): HostDexIndex {
            val classes = LinkedHashMap<String, HostClass>()
            for (dex in dexes) {
                val image = DexImage.of(dex) ?: continue
                for (definition in image.definitions()) {
                    if (definition.name in classes) continue
                    classes[definition.name] = HostClass(definition.name, definition.superclass, definition.interfaces, definition.isAbstract) {
                        image.methodsOf(definition)
                    }
                }
            }
            val index = HostDexIndex(classes)
            classes.values.forEach { it.bind(index) }
            return index
        }
    }
}

private class Definition(
    val name: String,
    val superclass: String?,
    val interfaces: List<String>,
    val isAbstract: Boolean,
    val classDataOffset: Int,
)

/** Minimal DEX reader: header tables, class definitions and `class_data_item`. */
private class DexImage private constructor(private val data: ByteArray) {
    private val stringOffsets = table(56)
    private val typeOffsets = table(64)
    private val protoOffset = u32(76)
    private val methodCount = u32(88)
    private val methodOffset = u32(92)
    private val strings = HashMap<Int, String>()

    /** A DEX image starts with `dex\n035..041\0`; anything else (CDX, truncated) is skipped. */
    companion object {
        fun of(data: ByteArray): DexImage? {
            if (data.size < 112 || data[0] != 'd'.code.toByte() || data[1] != 'e'.code.toByte() ||
                data[2] != 'x'.code.toByte() || data[3] != '\n'.code.toByte() || data[7] != 0.toByte()) return null
            return runCatching { DexImage(data) }.getOrNull()
        }
    }

    init {
        require(stringOffsets.isNotEmpty() && typeOffsets.isNotEmpty() && methodCount > 0) { "DEX tables are missing" }
    }

    private fun table(sizeAt: Int): IntArray {
        val size = u32(sizeAt)
        val offset = u32(sizeAt + 4)
        require(size in 0..4_000_000 && offset + size * 4L <= data.size) { "DEX table is out of range" }
        return IntArray(size) { u32(offset + it * 4) }
    }

    private fun u32(at: Int): Int {
        require(at >= 0 && at + 4 <= data.size) { "DEX read past the end" }
        return (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8) or
            ((data[at + 2].toInt() and 0xFF) shl 16) or ((data[at + 3].toInt() and 0xFF) shl 24)
    }

    private fun u16(at: Int): Int {
        require(at >= 0 && at + 2 <= data.size) { "DEX read past the end" }
        return (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)
    }

    private fun uleb(cursor: IntArray): Int {
        var result = 0
        var shift = 0
        while (true) {
            require(cursor[0] in 0 until data.size) { "DEX uleb128 past the end" }
            val byte = data[cursor[0]++].toInt() and 0xFF
            result = result or ((byte and 0x7F) shl shift)
            if (byte and 0x80 == 0) return result
            shift += 7
            require(shift <= 35) { "DEX uleb128 is too long" }
        }
    }

    private fun string(index: Int): String = strings.getOrPut(index) {
        val cursor = IntArray(1) { stringOffsets[index] }
        uleb(cursor)
        val start = cursor[0]
        var end = start
        while (end < data.size && data[end] != 0.toByte()) end++
        String(data, start, end - start, Charsets.UTF_8)
    }

    private fun typeName(typeIndex: Int): String {
        val descriptor = string(typeOffsets[typeIndex])
        return if (descriptor.length > 2 && descriptor[0] == 'L' && descriptor.endsWith(";")) {
            descriptor.substring(1, descriptor.length - 1).replace('/', '.')
        } else descriptor
    }

    private fun typeList(offset: Int): List<String> {
        if (offset == 0) return emptyList()
        return List(u32(offset)) { typeName(u16(offset + 4 + it * 2)) }
    }

    private fun method(methodIndex: Int): Pair<String, Int> {
        val at = methodOffset + methodIndex * 8
        return string(u32(at + 4)) to u16(at + 2)
    }

    private fun prototype(protoIndex: Int): Pair<String, List<String>> {
        val at = protoOffset + protoIndex * 12
        return typeName(u32(at + 4)) to typeList(u32(at + 8))
    }

    fun definitions(): List<Definition> {
        val count = u32(96)
        val offset = u32(100)
        require(count in 0..4_000_000 && offset + count * 32L <= data.size) { "DEX class table is out of range" }
        return List(count) { index ->
            val at = offset + index * 32
            val superclass = u32(at + 8)
            // ACC_INTERFACE is 0x200 and ACC_ABSTRACT 0x400; every interface is abstract as well.
            Definition(typeName(u32(at)), if (superclass == -1) null else typeName(superclass), typeList(u32(at + 12)),
                u32(at + 4) and 0x600 != 0, u32(at + 24))
        }
    }

    fun methodsOf(definition: Definition): List<HostMethod> {
        if (definition.classDataOffset == 0) return emptyList()
        val cursor = IntArray(1) { definition.classDataOffset }
        val staticFields = uleb(cursor)
        val instanceFields = uleb(cursor)
        val directMethods = uleb(cursor)
        val virtualMethods = uleb(cursor)
        repeat(staticFields + instanceFields) { uleb(cursor); uleb(cursor) }
        val members = ArrayList<HostMethod>(directMethods + virtualMethods)
        for (count in intArrayOf(directMethods, virtualMethods)) {
            var index = 0
            repeat(count) {
                index += uleb(cursor)
                val flags = uleb(cursor)
                uleb(cursor)
                val (name, proto) = method(index)
                val (returns, parameters) = prototype(proto)
                val constructor = flags and 0x10000 != 0 || name == "<init>" || name == "<clinit>"
                members += HostMethod(if (constructor) "<init>" else name, returns, parameters, flags and 0x8 != 0,
                    flags and 0x1 != 0, constructor)
            }
        }
        return members
    }
}
