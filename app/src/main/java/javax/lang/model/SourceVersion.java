package javax.lang.model;

/**
 * 给 Rhino 用的占位类。
 *
 * Rhino 1.7.14 里有一处引用了 javax.lang.model.SourceVersion —— 那是 JDK 的类，
 * Android 的 bootclasspath 里没有，于是在真机上第一次解析脚本就炸：
 *
 *   NoClassDefFoundError: Failed resolution of: Ljavax/lang/model/SourceVersion;
 *
 * 我们自己补一个同名同包的最小实现，让类加载器能找到。
 * 它只在 Rhino 内部的版本判断里被摸一下，不参与真正的脚本执行。
 */
public enum SourceVersion {
    RELEASE_0, RELEASE_1, RELEASE_2, RELEASE_3, RELEASE_4,
    RELEASE_5, RELEASE_6, RELEASE_7, RELEASE_8;

    public static SourceVersion latest() {
        return RELEASE_8;
    }

    public static SourceVersion latestSupported() {
        return RELEASE_8;
    }

    public static boolean isIdentifier(CharSequence name) {
        return name != null && name.length() > 0;
    }

    public static boolean isName(CharSequence name) {
        return name != null && name.length() > 0;
    }

    public static boolean isKeyword(CharSequence s) {
        return false;
    }
}
