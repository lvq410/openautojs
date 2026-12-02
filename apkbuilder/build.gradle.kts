plugins {
    id("com.android.library")
    id("kotlin-android")
}

android {
    buildToolsVersion = versions.buildTool
    compileSdk = versions.compile

    defaultConfig {
        minSdk = versions.mini
        targetSdk = versions.target
        testInstrumentationRunner = "android.support.test.runner.AndroidJUnitRunner"
    }
    buildTypes {
        named("release") {
            isMinifyEnabled = false
            setProguardFiles(
                listOf(
                    getDefaultProguardFile("proguard-android.txt"),
                    "proguard-rules.pro"
                )
            )
        }
    }


}

dependencies {

    implementation("com.squareup.okhttp3:okhttp:4.10.0")
    //固定用 1.8.0，不要升到 1.9.0。
    //
    //1.9.0 的 AccessibilityNodeInfoCompat 新增了 getExtraRenderingInfo()，
    //其返回类型 android.view.accessibility.AccessibilityNodeInfo$ExtraRenderingInfo
    //是 Android 14 (API 34) 才有的框架类。在 Android 9/10 等老设备上，
    //Rhino 通过 JavaMembers 反射遍历该类所有方法时会对这个返回类型调 getReturnType()，
    //系统解析不到类，进而死锁——表现为任何元素查找（text(...).findOne()、
    //selector().find().get(0)）都会永久卡住。
    //实测小米 Max 3 (Android 9) 上必现，AutoX.js 6 用 1.8.0 所以没事。
    implementation("androidx.core:core-ktx:1.8.0")
//    testImplementation("org.springframework.boot:spring-boot-starter-test") {
//        exclude("junit", "junit")
//    }
    androidTestImplementation("androidx.test.espresso:espresso-core:3.1.1-alpha01") {
        exclude(group = "com.android.support", module = "support-annotations")
    }
    testImplementation("junit:junit:4.13.2")
    api(fileTree("libs") { include("*.jar") })
    api(files("libs/tiny-sign-0.9.jar"))
    api(files("libs/commons-io-2.5.jar"))
}
repositories {
    mavenCentral()
}
