package de.snowii.extractor.extractors

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import de.snowii.extractor.Extractor
import net.minecraft.core.Registry
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.network.codec.EnumStreamCodec
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.game.GamePacketTypes
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import java.lang.invoke.MethodType
import java.lang.reflect.*
import java.util.function.IntFunction
import java.util.function.Supplier
import java.util.function.UnaryOperator
import kotlin.streams.asSequence

class StreamCodecs : Extractor.Extractor {
    var server: MinecraftServer? = null
    var candidateFields: HashSet<Field> = HashSet()

    override fun fileName(): String {
        return "stream_codecs.json"
    }

    override fun extract(server: MinecraftServer): JsonElement {
        this.server = server

        val typesToInspect = HashSet<String>()

        val allClasses = findAllClasses()

        val candidateFields = HashSet<Field>()
        for (cls in allClasses) {
            val streamCodecs = extractStreamCodecsInClass(cls)
            candidateFields.addAll(streamCodecs)

            for (field in streamCodecs) {
                typesToInspect.add(cls.name + "::" + field.name)
            }
        }
        this.candidateFields = candidateFields

        // typesToInspect.clear()
        // typesToInspect.add("net.minecraft.advancements.AdvancementType::STREAM_CODEC")

        val obj = JsonObject()
        for (type in typesToInspect.toSortedSet().toTypedArray()) {
            val (className, fieldName) = type.split("::")

            val classInstance = Class.forName(className)

            val field: Field
            try {
                field = classInstance.getDeclaredField(fieldName)
            } catch (e: NoSuchFieldException) {
                continue
            }

            field.isAccessible = true
            val fieldValue = field.get(null)

            obj.add("$className::$fieldName", handleCodec(fieldValue, field, true))
        }
        return obj
    }

    fun handleCodec(
        codec: Any,
        field: Field? = null,
        isBaseClass: Boolean = false
    ): JsonElement {
        if (!isBaseClass) {
            val streamCodecField = findStreamCodecFieldFromValue(codec)
            if (streamCodecField != null) {
                val className = streamCodecField.declaringClass.name
                val fieldName = streamCodecField.name
                return JsonPrimitive("$className::$fieldName")
            }
        }

        if (codec.javaClass.name == "net.minecraft.core.component.TypedDataComponent$1") {
            // a fake (but correct) representation, so users at least have a
            // way to get data components
            val obj = JsonObject()
            obj.addProperty("method", "dispatch")
            obj.add("variants", extractDispatchVariants(Registries.DATA_COMPONENT_TYPE as ResourceKey<*>, null))
            return obj
        }
        if (codec is EnumStreamCodec<*> && field != null) {
            val generic = field.genericType
            if (generic is ParameterizedType) {
                val enumType = generic.actualTypeArguments.last()
                if (enumType is Class<*>) {
                    val obj = JsonObject()
                    obj.addProperty("method", "enumCodec")
                    obj.add("variants", handleEnum(enumType))
                    return obj
                }
            }

        }

        if (codec.javaClass.enclosingMethod == null) {
            return JsonPrimitive("unknown class: " + codec.javaClass.name.split('/').first())
        }

        val obj = JsonObject()
        val method = codec.javaClass.enclosingMethod.name
        obj.addProperty("method", method)

        if (method == "composite") {
            handleCompositeCodec(obj, codec)
            return obj
        }
        if (method == "dispatch") {
            handleDispatchCodec(obj, codec)
            return obj
        }


        for (field in codec.javaClass.declaredFields) {
            field.isAccessible = true
            val fieldValue = field.get(codec)
            var name = field.name.substringAfter('$')

            if (method == "of" && (name == "decoder" || name == "encoder")) {
                // manual impl
                continue
            }
            if (method == "ofMember" && (name == "decoder" || name == "encoder")) {
                // manual impl
                continue
            }
            if (method == "map" && (name == "to" || name == "from")) {
                continue
            }
            if (method == "unit" && name == "instance") {
                // unit fields have nothing
                continue
            }
            if (method == "registry" && name == "mapExtractor") {
                continue
            }
            if (method == "holderSet" && name == "holderCodec") {
                // redundant with the already-present registryKey field
                continue
            }
            if (method == "fromCodecWithRegistries") {
                // this is an nbt field; the rest of the fields are trying to
                // reference non-stream codecs so they error and are not super useful to us
                continue
            }


            if (name == "type") {
                // avoid collisons
                name = "kind"
            } else if (name == "0") {
                name = "inner"
            }

            if (method == "idMapper") {
                if (name != "byId") continue
                val idClass = (fieldValue as IntFunction<*>).apply(0).javaClass
                if (idClass.isEnum) {
                    obj.add("variants", handleEnum(idClass))
                    continue
                }
            }

            val asNumber = fieldValue as? Number
            if (asNumber != null) {
                obj.addProperty(name, asNumber)
                continue
            }
            val asIntFunction = fieldValue as? IntFunction<*>
            if (asIntFunction != null) {
                obj.addProperty(name, asIntFunction.apply(0).javaClass.name)
                continue
            }
            val asRegistryKey = fieldValue as? ResourceKey<*>
            if (asRegistryKey != null) {
                obj.addProperty(name, asRegistryKey.identifier().toString())
                continue
            }
            // StreamCodec.recursive, like in DataComponentType.factory
            @Suppress("UNCHECKED_CAST")
            val asUnaryOperator = fieldValue as? UnaryOperator<StreamCodec<*, *>?>
            if (asUnaryOperator != null) {
                obj.add(name, handleCodec(asUnaryOperator.apply(codec as StreamCodec<*, *>) as Any))
                continue
            }

            obj.add(name, handleCodec(fieldValue))
        }
        return obj
    }

    fun handleEnum(cls: Class<*>): JsonArray {
        val arr = JsonArray()
        for (variant in cls.enumConstants) {
            val variant = variant as Enum<*>
            val obj = JsonObject()
            for (field in cls.declaredFields) {
                field.isAccessible = true
                if (Modifier.isStatic(field.modifiers)) continue

                // ids are by index, but we provide other fields for the user's convenience
                when (val fieldValue = field.get(variant)) {
                    is Number -> obj.addProperty(field.name, fieldValue)
                    is String -> obj.addProperty(field.name, fieldValue)
                    is StreamCodec<*, *> -> obj.add(field.name, handleCodec(fieldValue))
                    is Supplier<*> -> {
                        if (fieldValue.get() is StreamCodec<*, *>) {
                            obj.add(field.name, handleCodec(fieldValue.get()))
                        }
                    }

                    else -> {
                        // don't bother if the type is too complex tho
                    }
                }
            }
            arr.add(obj)
        }
        return arr
    }

    fun handleCompositeCodec(obj: JsonObject, codec: Any) {
        val fieldNamesFromGetters = JsonArray()
        val fieldTypes = JsonArray()
        val fieldJavaTypeNames = ArrayList<String>()
        var gettersSuccessful = true

        var possibleConstructorClasses = ArrayList<Class<*>>()

        for ((i, field) in codec.javaClass.declaredFields.withIndex()) {
            field.isAccessible = true
            val fieldValue = field.get(codec)
            if (field.name == $$"val$constructor") {
                if (fieldValue.javaClass.isSynthetic) {
                    val m = getMethodsInConstantPool(fieldValue.javaClass).lastOrNull()
                    if (m != null) {
                        // necessary if we're not using the constructor (like
                        // ShapedRecipePattern::createFromNetwork)
                        possibleConstructorClasses.add(m.returnType)
                    }
                }

                // the method thing doesn't work if it's calling the ::new constructor
                val cls = getFirstClassInConstantPool(fieldValue.javaClass)
                    ?: throw Error("couldn't parse constant pool")
                possibleConstructorClasses.add(cls)

            } else if (field.name.startsWith($$"val$codec")) {
                val codecType = handleCodec(fieldValue)
                fieldTypes.add(codecType)
            } else if (field.name.startsWith($$"val$getter")) {
                val getterMethod = getMethodsInConstantPool(fieldValue.javaClass).firstOrNull()
                if (getterMethod == null) {
                    gettersSuccessful = false
                    fieldNamesFromGetters.add("???")
                } else {
                    fieldJavaTypeNames.add(getBoxedTypeName(getterMethod.returnType))
                    if (getterMethod.isSynthetic) {
                        // lambda like `o -> o.commonInfo`, too hard to get the inner name :(
                        fieldNamesFromGetters.add("???")
                    } else {
                        fieldNamesFromGetters.add(getterMethod.name)
                    }
                }
            }
        }

        fun constructorMatches(params: Array<Parameter>): Boolean {
            if (params.size != fieldTypes.size()) return false

            // validate the params against fieldJavaTypeNames (unless it
            // broke)
            var mismatchingTypes = false
            if (gettersSuccessful) {
                for ((param, expectedTypeName) in params.zip(fieldJavaTypeNames)) {
                    val paramTypeName = getBoxedTypeName(param.type)
                    if (paramTypeName != expectedTypeName) {
                        // println("mismatching param type, $paramTypeName != $expectedTypeName")
                        return false
                    }
                }
            }
            return true
        }

        val fieldNamesFromConstructor = JsonArray()
        for (constructorClass in possibleConstructorClasses) {
            // there may be multiple constructors with different signatures, so
            // find the one that looks right
            for (ctor in constructorClass.declaredConstructors) {
                if (!constructorMatches(ctor.parameters)) continue
                for (param in ctor.parameters) {
                    fieldNamesFromConstructor.add(param.name)
                }
                break
            }
            if (!fieldNamesFromConstructor.isEmpty) break
            // not a constructor, so scan the methods instead
            for (m in constructorClass.declaredMethods) {
                if (m.returnType != constructorClass) continue
                if (m.isSynthetic) continue
                if (!constructorMatches(m.parameters)) continue
                for (param in m.parameters) {
                    fieldNamesFromConstructor.add(param.name)
                }
                break
            }
            if (!fieldNamesFromConstructor.isEmpty) break
        }

        val fieldNames = if (fieldNamesFromConstructor.size() == fieldTypes.size()) {
            // the getter names sometimes include a "get" prefix which is
            // suboptimal, so we prefer the constructor names when possible
            fieldNamesFromConstructor
        } else {
            fieldNamesFromGetters
        }

        val fields = JsonArray()
        for ((n, t) in fieldNames.zip(fieldTypes)) {
            val field = JsonObject()
            field.add("name", n)
            field.add("type", t)
            fields.add(field)
        }
        obj.add("fields", fields)
    }

    fun getBoxedTypeName(type: Class<*>): String {
        // https://stackoverflow.com/questions/1704634/simple-way-to-get-wrapper-class-type-in-java/62219759#62219759
        return MethodType.methodType(type).wrap().returnType().name
    }

    fun getConstantPoolItems(cls: Class<*>, getter: String): List<Any> {
        val getConstantPool = Class::class.java.getDeclaredMethod("getConstantPool")
        getConstantPool.isAccessible = true
        val constantPool = getConstantPool.invoke(cls)
        val getSize = constantPool.javaClass.getDeclaredMethod("getSize")
        val getClassAt = constantPool.javaClass.getDeclaredMethod(getter, Int::class.java)
        getSize.isAccessible = true
        getClassAt.isAccessible = true
        val size = getSize.invoke(constantPool) as Int
        val items = ArrayList<Any>()
        for (i in 0..size) {
            try {
                items.add(getClassAt.invoke(constantPool, i))
            } catch (e: Exception) {
            }
        }
        return items
    }

    fun getFirstClassInConstantPool(fieldClass: Class<*>): Class<*>? {
        for (item in getConstantPoolItems(fieldClass, "getClassAt")) {
            try {
                val cls = item as Class<*>
                if (cls != Any::class.java && cls != fieldClass) {
                    return cls
                }
            } catch (e: Exception) {
            }
        }
        return null
    }

    fun getMethodsInConstantPool(cls: Class<*>): List<Method> {
        val methods = ArrayList<Method>()
        for (item in getConstantPoolItems(cls, "getMethodAt")) {
            try {
                methods.add(item as Method)
            } catch (e: Exception) {
            }
        }
        return methods
    }

    fun findStreamCodecFieldFromValue(value: Any): Field? {
        for (field in this.candidateFields) {
            if (field.get(null) == value) {
                return field
            }
        }
        return null
    }

    fun findAllClasses(): HashSet<Class<*>> {
        val queue = ArrayList<Class<*>>()
        val seen = HashSet<Class<*>>()
        queue.add(GamePacketTypes::class.java)
        seen.add(GamePacketTypes::class.java)
        while (queue.isNotEmpty()) {
            val cls = queue.removeAt(queue.size - 1)

            for (item in getConstantPoolItems(cls, "getClassAt")) {
                try {
                    val innerCls = item as Class<*>
                    if (innerCls.name.startsWith("net.minecraft.") && !seen.contains(innerCls)) {
                        queue.add(innerCls)
                        seen.add(innerCls)
                    }
                } catch (e: Exception) {
                }
            }
        }

        return seen
    }

    fun extractStreamCodecsInClass(cls: Class<*>): List<Field> {
        val out = ArrayList<Field>()
        for (field in cls.declaredFields) {
            if (!Modifier.isStatic(field.modifiers)) continue
            if (!StreamCodec::class.java.isAssignableFrom(field.type)) continue
            field.isAccessible = true
            out.add(field)
        }
        return out
    }

    fun handleDispatchCodec(obj: JsonObject, codec: Any) {
        for ((i, field) in codec.javaClass.declaredFields.withIndex()) {
            field.isAccessible = true
            val fieldValue = field.get(codec)
            if (field.name.startsWith($$"this$0")) {
                val codecType = handleCodec(fieldValue)
                obj.add("key", codecType)

                val registryKeyField: Field
                try {
                    registryKeyField = fieldValue.javaClass.getDeclaredField($$"val$registryKey")
                } catch (e: NoSuchFieldException) {
                    continue
                }

                registryKeyField.isAccessible = true
                val registryKey = registryKeyField.get(fieldValue) as ResourceKey<*>

                obj.add("variants", extractDispatchVariants(registryKey, codec))
            }
        }

    }

    fun extractDispatchVariants(registryKey: ResourceKey<*>, originalCodec: Any?): JsonArray {
        val variants = JsonArray()

        @Suppress("UNCHECKED_CAST")
        val registry = this.server!!.registryAccess().lookupOrThrow<Any>(registryKey as ResourceKey<Registry<*>>)
        for ((item, id) in registry.asSequence().zip(registry.listElementIds().asSequence())) {
            val variantJson = JsonObject()
            variantJson.addProperty("id", id.identifier().toString())

            var hasSetCodec = false

            // this path is used by DebugSubscription
            if (originalCodec != null) {
                try {
                    val streamCodecField = findStreamCodecFieldFromValue(originalCodec)
                    if (streamCodecField != null) {
                        val codecStreamCodecMethod =
                            streamCodecField.declaringClass.getDeclaredMethod("streamCodec", item.javaClass)
                        codecStreamCodecMethod.isAccessible = true
                        val variantStreamCodec = codecStreamCodecMethod.invoke(null, item)
                        variantJson.add("codec", handleCodec(variantStreamCodec))
                        hasSetCodec = true
                    }

                } catch (e: InvocationTargetException) {
                    try {
                        throw e.targetException
                    } catch (e: NullPointerException) {
                        // this happens with dedicated_server_tick_time and i'm confused
                    }
                } catch (e: NoSuchMethodException) {
                }
            }

            if (!hasSetCodec) {
                try {
                    val variantStreamCodecMethod = item.javaClass.getDeclaredMethod("streamCodec")
                    variantStreamCodecMethod.isAccessible = true
                    val variantStreamCodec = variantStreamCodecMethod.invoke(item)
                    variantJson.add("codec", handleCodec(variantStreamCodec))
                } catch (e: NoSuchMethodException) {
                }
            }

            variants.add(variantJson)
        }

        return variants
    }

}