# Rules for the classes in com.posthog:posthog, and for Gson and OkHttp, ship in its jar (META-INF/proguard/posthog.pro).

# Surveys
# Persisted progress must remain readable after an app update with a different R8 mapping.
-keep class com.posthog.android.surveys.SurveyProgress { *; }
-keep class com.posthog.android.surveys.StoredSurveyResponse { *; }

# used in reflection to check if compose is available at runtime
-keepnames class androidx.compose.ui.platform.AndroidComposeView

# Match native interop targets to the Compose layout that actually won the hit test.
-keep class androidx.compose.ui.viewinterop.AndroidViewHolder {
    public androidx.compose.ui.node.LayoutNode getLayoutNode();
}

# Read in reflection: added in Compose 1.4, after the version the SDK compiles against.
-keepclassmembers class androidx.compose.ui.text.TextStyle {
    public androidx.compose.ui.graphics.drawscope.DrawStyle getDrawStyle();
}
-keepclassmembers class androidx.compose.ui.text.SpanStyle {
    public androidx.compose.ui.graphics.drawscope.DrawStyle getDrawStyle();
}

# Read in reflection: text semantics hidden by clearAndSetSemantics, newer than the version the SDK compiles against.
-keepclassmembers class * extends androidx.compose.ui.node.NodeCoordinator {
    public androidx.compose.ui.Modifier$Node getTail();
}
-keepclassmembers class * implements androidx.compose.ui.node.SemanticsModifierNode {
    public void applySemantics(androidx.compose.ui.semantics.SemanticsPropertyReceiver);
}
-keepnames class androidx.compose.ui.node.DelegatingNode
-keepnames class androidx.compose.ui.node.NodeCoordinator

# Session replay walks the Compose layout tree to mask images that have no semantics.
-keepclassmembers class androidx.compose.ui.node.LayoutNode {
    java.util.List getChildren$ui();
    java.util.List getChildren$ui_release();
    java.util.List getChildrenInfo();
    *** getNodes$ui();
    *** getNodes$ui_release();
    *** getLayoutDirection();
    *** getDensity();
}
-keepclassmembers class androidx.compose.ui.node.NodeChain {
    *** getHead$ui();
    *** getHead$ui_release();
}
-keepnames class androidx.compose.ui.Modifier$Node
# Session replay calls draw() with a Proxy ContentDrawScope. Pin the interface so R8 can't merge it
# into its only compiled implementation or bind drawContent() to it, which would fail the call.
-keepnames interface androidx.compose.ui.node.DrawModifierNode
-keepclassmembers interface androidx.compose.ui.node.DrawModifierNode {
    void draw(androidx.compose.ui.graphics.drawscope.ContentDrawScope);
}
-keep,allowobfuscation interface androidx.compose.ui.graphics.drawscope.ContentDrawScope {
    void drawContent();
}
# A delegate's drawing can't be recorded, so session replay looks for this class by name.
-keepnames class androidx.compose.ui.node.DelegatingNode
# Session replay looks for drawBehind by name, the only draw it replays.
-keepnames class androidx.compose.ui.draw.DrawBackgroundModifier
# Session replay reads this node's element to skip old-style modifiers that don't draw.
-keepnames class androidx.compose.ui.node.BackwardsCompatNode
-keepclassmembers class androidx.compose.ui.node.BackwardsCompatNode {
    public androidx.compose.ui.Modifier$Element getElement();
}
-keepnames class androidx.compose.ui.graphics.painter.BrushPainter
-keepclassmembers class androidx.compose.ui.Modifier$Node {
    *** getChild$ui();
    *** getChild$ui_release();
}

# Uncomment this to preserve the line number information for
# debugging stack traces.
-keepattributes SourceFile,LineNumberTable

##---------------Begin: proguard configuration for Firebase Messaging (compileOnly)  ----------
-dontwarn com.google.firebase.messaging.**
-dontwarn com.google.firebase.installations.**
-dontwarn com.google.firebase.FirebaseApp
-dontwarn com.google.firebase.FirebaseOptions
-dontwarn com.google.android.gms.tasks.**

# used in reflection to check if Firebase Messaging is available at runtime
-keepnames class com.google.firebase.messaging.FirebaseMessaging
##---------------End: proguard configuration for Firebase Messaging (compileOnly)  ----------

# Dead-tap response observation classifies only these known library View implementations.
# Preserve names, not members or unused classes; app-defined custom drawing still fails closed.
-keepnames class androidx.appcompat.widget.* extends android.view.View
-keepnames class com.google.android.material.** extends android.view.View
-keepnames class androidx.compose.ui.platform.* extends android.view.View
-keepnames class androidx.compose.ui.viewinterop.* extends android.view.View
-keepnames class androidx.compose.material.ripple.RippleContainer
-keepnames class androidx.compose.material.ripple.RippleHostView

# App Functions: $app_action_error_type labels androidx.appfunctions exceptions by class name.
-keepnames class * extends androidx.appfunctions.AppFunctionException
