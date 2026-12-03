# Session replay: Gson serializes these by field name. RREvent subclasses only inherit its fields.
-keep class com.posthog.internal.replay.RREvent { <fields>; <init>(...); }
-keep class com.posthog.internal.replay.RRWireframe { <fields>; <init>(...); }
-keep class com.posthog.internal.replay.RRIncrementalMutationData { <fields>; <init>(...); }
-keep class com.posthog.internal.replay.RRMutatedNode { <fields>; <init>(...); }
-keep class com.posthog.internal.replay.RRRemovedNode { <fields>; <init>(...); }
-keep class com.posthog.internal.replay.RRIncrementalMouseInteractionData { <fields>; <init>(...); }
-keep class com.posthog.internal.replay.RRMousePosition { <fields>; <init>(...); }

# Surveys: Gson deserializes these from the remote config by field name. Most are only created by Gson.
-keep class com.posthog.surveys.Survey { <fields>; <init>(...); }
-keep class com.posthog.surveys.SurveyAppearance { <fields>; <init>(...); }
-keep class com.posthog.surveys.SurveyConditions { <fields>; <init>(...); }
-keep class com.posthog.surveys.SurveyEventConditions { <fields>; <init>(...); }
-keep class com.posthog.surveys.SurveyEventCondition { <fields>; <init>(...); }
-keep class com.posthog.surveys.SurveyPropertyFilter { <fields>; <init>(...); }
-keep class com.posthog.surveys.SurveyFeatureFlagKeyValue { <fields>; <init>(...); }
-keep class com.posthog.surveys.SurveyTranslation { <fields>; <init>(...); }
-keep class com.posthog.surveys.SurveyQuestionTranslation { <fields>; <init>(...); }
-keep class com.posthog.surveys.SurveyQuestion { <fields>; <init>(...); }
-keep class com.posthog.surveys.OpenSurveyQuestion { <fields>; <init>(...); }
-keep class com.posthog.surveys.LinkSurveyQuestion { <fields>; <init>(...); }
-keep class com.posthog.surveys.RatingSurveyQuestion { <fields>; <init>(...); }
-keep class com.posthog.surveys.SingleSurveyQuestion { <fields>; <init>(...); }
-keep class com.posthog.surveys.MultipleSurveyQuestion { <fields>; <init>(...); }
