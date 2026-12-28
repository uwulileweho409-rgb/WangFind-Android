# Only for the measure target. Its separate instrumentation APK calls these
# shared-library members. An obfuscation map cannot restore a removed API.

# AndroidJUnitRunner 1.6.2, MonitoringInstrumentation / AndroidXTracer 1.7.2
# and ActivityScenario 1.6.1 start and end sections in androidx.tracing 1.2.0.
-keep,allowoptimization class androidx.tracing.Trace {
    public static void beginSection(java.lang.String);
    public static void endSection();
    public static void forceEnableAppTracing();
}
# ActivityScenario and its generated enum switch table.
-keep enum androidx.lifecycle.Lifecycle$State {
    public static final androidx.lifecycle.Lifecycle$State CREATED;
    public static final androidx.lifecycle.Lifecycle$State STARTED;
    public static final androidx.lifecycle.Lifecycle$State RESUMED;
    public static final androidx.lifecycle.Lifecycle$State DESTROYED;
    public static androidx.lifecycle.Lifecycle$State[] values();
}

# monitor 1.7.2 uses Kotlin in AppComponentFactoryRegistry and TestDirCalculator.
-keep,allowoptimization class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNullParameter(java.lang.Object, java.lang.String);
    public static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
    public static boolean areEqual(java.lang.Object, java.lang.Object);
    public static void checkNotNull(java.lang.Object);
}
-keep class kotlin.jvm.internal.Lambda {
    public <init>(int);
}
-keep interface kotlin.jvm.functions.Function0 {
    public java.lang.Object invoke();
}
-keep interface kotlin.Lazy {
    public java.lang.Object getValue();
}
# Kotlin 2.0.21's LazyKt inherits the specific factory via these two superclasses.
-keep class kotlin.LazyKt
-keep class kotlin.LazyKt__LazyKt
-keep class kotlin.LazyKt__LazyJVMKt {
    public static kotlin.Lazy lazy(kotlin.jvm.functions.Function0);
}
