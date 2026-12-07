package com.posthog.internal

import com.posthog.PROJECT_TOKEN
import com.posthog.PostHogConfig
import com.posthog.PostHogEvent
import com.posthog.internal.replay.RRCustomEvent
import com.posthog.internal.replay.RRDocumentNode
import com.posthog.internal.replay.RRDomContentLoadedEvent
import com.posthog.internal.replay.RRFullSnapshotEvent
import com.posthog.internal.replay.RRIncrementalMouseInteractionData
import com.posthog.internal.replay.RRIncrementalMouseInteractionEvent
import com.posthog.internal.replay.RRIncrementalMutationData
import com.posthog.internal.replay.RRIncrementalSnapshotEvent
import com.posthog.internal.replay.RRLoadedEvent
import com.posthog.internal.replay.RRMetaEvent
import com.posthog.internal.replay.RRPluginEvent
import com.posthog.internal.replay.RRWireframe
import com.posthog.surveys.LinkSurveyQuestion
import com.posthog.surveys.MultipleSurveyQuestion
import com.posthog.surveys.OpenSurveyQuestion
import com.posthog.surveys.RatingSurveyQuestion
import com.posthog.surveys.SingleSurveyQuestion
import com.posthog.surveys.Survey
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * R8 renames whatever posthog.pro does not keep, so every class that Gson reads or writes by
 * reflection, starting from the roots below, must have a rule there, and no rule may name
 * anything else. A model that no root reaches is not checked, so add new models to the roots.
 */
internal class PostHogKeepRulesTest {
    private val gson = PostHogSerializer(PostHogConfig(PROJECT_TOKEN)).gson

    private val deserializedRoots =
        listOf(
            PostHogEvent::class.java,
            PostHogFlagsResponse::class.java,
            PostHogRemoteConfigResponse::class.java,
            FeatureFlag::class.java,
            // GsonSurveyQuestionAdapter picks the question classes by the question type.
            Survey::class.java,
            OpenSurveyQuestion::class.java,
            LinkSurveyQuestion::class.java,
            RatingSurveyQuestion::class.java,
            SingleSurveyQuestion::class.java,
            MultipleSurveyQuestion::class.java,
        )

    private val serializedRoots =
        listOf(
            PostHogBatchEvent::class.java,
            PostHogPushSubscriptionRequest::class.java,
            // RREvent.data and RRPluginEvent's payload are typed Any, so Gson only sees these classes at
            // runtime and the test can't find them. Add any new class that goes into data or payload here.
            RRMetaEvent::class.java,
            RRFullSnapshotEvent::class.java,
            RRIncrementalSnapshotEvent::class.java,
            RRIncrementalMouseInteractionEvent::class.java,
            RRCustomEvent::class.java,
            RRPluginEvent::class.java,
            RRLoadedEvent::class.java,
            RRDomContentLoadedEvent::class.java,
            RRDocumentNode::class.java,
            RRWireframe::class.java,
            RRIncrementalMutationData::class.java,
            RRIncrementalMouseInteractionData::class.java,
        )

    // Gson writes this HashMap subclass with its Map adapter, not by reflection. Its rule is older than this test.
    private val keptWithoutReflection = setOf(PostHogFlagsRequest::class.java.name)

    @Test
    fun `keep rules list exactly the models Gson handles by reflection`() {
        val required = sortedSetOf<String>()
        val enumsWithoutAdapter = sortedSetOf<String>()
        val visited = mutableSetOf<Class<*>>()

        fun visit(
            cls: Class<*>,
            instantiated: Boolean,
        ) {
            if (!visited.add(cls) || !cls.name.startsWith("com.posthog.")) return
            val adapter = gson.getAdapter(cls).javaClass.name
            if (cls.isEnum) {
                if (adapter.contains("EnumTypeAdapter")) enumsWithoutAdapter.add(cls.name)
                return
            }
            if (!adapter.contains("ReflectiveTypeAdapterFactory")) return
            if (instantiated) required.add(cls.name)
            var current: Class<*>? = cls
            while (current != null && current != Any::class.java) {
                val fields = current.declaredFields.filter { serialized(it.modifiers) && !it.isSynthetic }
                if (fields.isNotEmpty()) required.add(current.name)
                fields.forEach { field -> classesIn(field.genericType).forEach { visit(it, instantiated) } }
                current = current.superclass
            }
        }

        deserializedRoots.forEach { visit(it, instantiated = true) }
        serializedRoots.forEach { visit(it, instantiated = false) }

        assertTrue(enumsWithoutAdapter.isEmpty(), "Enums Gson reads by constant name: $enumsWithoutAdapter")
        assertEquals(required + keptWithoutReflection, keptClasses())
    }

    private fun serialized(modifiers: Int): Boolean = !Modifier.isStatic(modifiers) && !Modifier.isTransient(modifiers)

    private fun classesIn(type: Type): List<Class<*>> =
        when (type) {
            is Class<*> -> if (type.isArray) classesIn(type.componentType) else listOf(type)
            is ParameterizedType -> classesIn(type.rawType) + type.actualTypeArguments.flatMap { classesIn(it) }
            is WildcardType -> type.upperBounds.flatMap { classesIn(it) }
            is GenericArrayType -> classesIn(type.genericComponentType)
            else -> emptyList()
        }

    private fun keptClasses(): Set<String> {
        val rules =
            javaClass.classLoader.getResource("META-INF/proguard/posthog.pro")!!.readText()
        return Regex("""^-keep class (com\.posthog\.\S+) \{""", RegexOption.MULTILINE)
            .findAll(rules)
            .map { it.groupValues[1] }
            .toSortedSet()
    }
}
