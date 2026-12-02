import java.util.*
import java.io.File

plugins {
    id("com.android.application")
    id("kotlin-android")
//    id("kotlin-android-extensions")
    id("com.jakewharton.butterknife")
    id("kotlin-kapt")
}

val AAVersion = "4.5.2"
//val SupportLibVersion = "28.0.0"

val propFile: File = File("E:/资料/jks/autojs-app/sign.properties");
val properties = Properties()
if (propFile.exists()) {
    propFile.inputStream().reader().use {
        properties.load(it)
    }
}

//configurations.all {
//    resolutionStrategy {
//        force("com.android.support:appcompat-v7:${SupportLibVersion}")
//        force("com.android.support:support-v4:${SupportLibVersion}")
//    }
//}
//强制把 androidx.core 钉在 1.8.0。
//
//1.9.0 的 AccessibilityNodeInfoCompat 新增 getExtraRenderingInfo()，返回类型是
//android.view.accessibility.AccessibilityNodeInfo$ExtraRenderingInfo（Android 14 才有的框架类）。
//在 Android 9/10 设备上，Rhino 的 JavaMembers 反射遍历该类方法时会对这个返回类型调
//getReturnType()，系统解析不到类后死锁 —— 所有元素查找（text().findOnce()、
//selector().find().get(0)）都会永久卡住。实测小米 Max 3 (Android 9) 必现。
//AutoX.js 6.5.8 用的是 1.8.0，所以没这个问题。
//这里用 force 是因为 apkbuilder/paddleocr 等多个模块各自声明了 core 依赖，
//Gradle 默认取最高版本，只在某一处改版本不生效。
configurations.all {
    resolutionStrategy {
        force("androidx.core:core:1.8.0")
        force("androidx.core:core-ktx:1.8.0")
    }
}

android {
    buildToolsVersion = versions.buildTool
    compileSdk = versions.compile

    defaultConfig {
        applicationId = "com.lvt4j.ajs"
        minSdk = versions.mini
        targetSdk = versions.target
        versionCode = versions.appVersionCode
        versionName = versions.appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
//        multiDexEnabled = true
        buildConfigField("boolean", "isMarket", "false")
        javaCompileOptions {
            annotationProcessorOptions {
                //必须固定为 manifest package（org.openautojs.autojs），不能跟随 applicationId，否则 kapt 找不到 R 类
                arguments["resourcePackageName"] = "org.openautojs.autojs"
                arguments["androidManifestFile"] = "$projectDir/src/main/AndroidManifest.xml"
            }
        }
        ndk {
            abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a"))
        }
    }
    buildFeatures {
        compose = true
    }
    viewBinding {
        isEnabled = true
    }
    lint {
        abortOnError = false
        disable.addAll(listOf("MissingTranslation", "ExtraTranslation"))
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.3.1"
        kotlinCompilerVersion = "1.7.10"
    }
    signingConfigs {
        if (propFile.exists()) {
            getByName("release") {
                storeFile = file(properties.getProperty("storeFile"))
                storePassword = properties.getProperty("storePassword")
                keyAlias = properties.getProperty("keyAlias")
                keyPassword = properties.getProperty("keyPassword")
            }
        }
    }
    splits {

        // Configures multiple APKs based on ABI.
        abi {

            // Enables building multiple APKs per ABI.
            isEnable = true

            // By default all ABIs are included, so use reset() and include to specify that we only
            // want APKs for x86 and x86_64.

            // Resets the list of ABIs that Gradle should create APKs for to none.
            reset()

            // Specifies a list of ABIs that Gradle should create APKs for.
            include("armeabi-v7a", "arm64-v8a")

            // Specifies that we do not want to also generate a universal APK that includes all ABIs.
            isUniversalApk = true
        }
    }
    buildTypes {
        named("debug") {
            isShrinkResources = false
            isMinifyEnabled = false
            setProguardFiles(
                listOf(
                    getDefaultProguardFile("proguard-android.txt"),
                    "proguard-rules.pro"
                )
            )
            if (propFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        named("release") {
            isShrinkResources = false
            isMinifyEnabled = false
            setProguardFiles(
                listOf(
                    getDefaultProguardFile("proguard-android.txt"),
                    "proguard-rules.pro"
                )
            )
            if (propFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    flavorDimensions.add("channel")
    productFlavors {
        create("common") {
            versionCode = versions.appVersionCode
            versionName = versions.appVersionName
            buildConfigField("String", "CHANNEL", "\"common\"")
//            buildConfigField("String", "APPID", "\"?id=21\"")
            manifestPlaceholders.putAll(mapOf("appName" to "@string/app_name"))
        }
    }

    sourceSets {
        getByName("main") {
            res.srcDirs("src/main/res", "src/main/res-i18n")
            jniLibs.srcDirs("/libs")
        }
    }

    configurations.all {
        resolutionStrategy.force("com.google.code.findbugs:jsr305:3.0.1")
        exclude(group = "org.jetbrains", module = "annotations-java5")
//        exclude(group = "com.atlassian.commonmark",) module = "commonmark"
        exclude(group = "com.github.atlassian.commonmark-java", module = "commonmark")
//        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    }

    packagingOptions {
        //ktor netty implementation("io.ktor:ktor-server-netty:2.0.1")
        resources.pickFirsts.addAll(
            listOf(
                "META-INF/io.netty.versions.properties",
                "META-INF/INDEX.LIST"
            )
        )
    }

}

/**
 * kapt 配置。
 *
 * correctErrorTypes=true：让 kapt 在注解处理器遇到的类型无法解析时生成占位类型，
 * 而不是直接产出非法的 stub。
 *
 * 背景：本项目用 AndroidAnnotations 处理 Kotlin 类上的 @EViewGroup / @ViewById 等注解。
 * kapt 在生成 Java stub 时，曾把这些注解的默认值写成 `value = null`
 * （如 `@ViewById(value = null)`），而 @ViewById.value 是 int，javac 随即报
 * "<空值>无法转换为int"，整个 :app:kaptCommonDebugKotlin 失败。
 * 该配置是 Kotlin 官方针对此类"注解处理器看不到类型"问题的推荐解法。
 */
kapt {
    correctErrorTypes = true
}

dependencies {

    implementation("androidx.localbroadcastmanager:localbroadcastmanager:1.1.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    val accompanist_version = "0.28.0"
    implementation("com.google.accompanist:accompanist-permissions:0.24.13-rc")
    implementation("com.google.accompanist:accompanist-pager-indicators:$accompanist_version")
    implementation("com.google.accompanist:accompanist-pager:$accompanist_version")
    implementation("com.google.accompanist:accompanist-swiperefresh:$accompanist_version")
    implementation("com.google.accompanist:accompanist-appcompat-theme:$accompanist_version")
    implementation("com.google.accompanist:accompanist-insets:$accompanist_version")
    implementation("com.google.accompanist:accompanist-insets-ui:$accompanist_version")
    implementation("com.google.accompanist:accompanist-systemuicontroller:$accompanist_version")
    implementation("com.google.accompanist:accompanist-webview:$accompanist_version")

    implementation("androidx.compose.ui:ui:$compose_version")
    implementation("androidx.compose.material:material:$compose_version")
    implementation("androidx.compose.ui:ui-tooling-preview:$compose_version")
    implementation("androidx.activity:activity-compose:1.6.1")
    implementation("org.chromium.net:cronet-embedded:108.5359.79")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:$compose_version")
    debugImplementation("androidx.compose.ui:ui-tooling:$compose_version")


    androidTestImplementation("androidx.test.espresso:espresso-core:3.1.1-alpha01") {
        exclude(group = "com.android.support", module = "support-annotations")
    }
    testImplementation("junit:junit:4.13.2")
    // Kotlin
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.6.4")
    // Android Annotations
    annotationProcessor("org.androidannotations:androidannotations:$AAVersion")
    kapt("org.androidannotations:androidannotations:$AAVersion")
    //noinspection GradleDependency
    implementation("org.androidannotations:androidannotations-api:$AAVersion")
    // ButterKnife
    implementation("com.jakewharton:butterknife:10.2.1") {
        exclude(group = "com.android.support")
    }
    annotationProcessor("com.jakewharton:butterknife-compiler:10.2.3")
    kapt("com.jakewharton:butterknife-compiler:10.2.3")
    // Android supports
    implementation("androidx.preference:preference-ktx:1.2.0")
    implementation("androidx.appcompat:appcompat:1.6.1") //
    implementation("androidx.cardview:cardview:1.0.0")
    implementation("com.google.android.material:material:1.8.0")
    // Personal libraries
    implementation("com.github.hyb1996:MutableTheme:1.0.0")
    // Material Dialogs
    implementation("com.afollestad.material-dialogs:core:0.9.2.3") {
        exclude(group = "com.android.support")
    }
    // Common Markdown
    implementation("com.github.atlassian:commonmark-java:commonmark-parent-0.9.0")
    // Android issue reporter (a github issue reporter)
    implementation("com.heinrichreimersoftware:android-issue-reporter:1.3.1") {
        exclude(group = "com.afollestad.material-dialogs")
        exclude(group = "com.android.support")
    }
    //MultiLevelListView
    implementation("com.github.hyb1996:android-multi-level-listview:1.1")
    //Licenses Dialog
    implementation("de.psdev.licensesdialog:licensesdialog:1.9.0")
    //Expandable RecyclerView
    implementation("com.bignerdranch.android:expandablerecyclerview:3.0.0-RC1")
    //FlexibleDivider
    implementation("com.yqritc:recyclerview-flexibledivider:1.4.0")
    //???
    implementation("com.wang.avi:library:2.1.3")
    //Commons-lang
    implementation("org.apache.commons:commons-lang3:3.12.0")
    // 证书签名相关
    implementation("com.madgag.spongycastle:bcpkix-jdk15on:1.56.0.0")
    //Expandable RecyclerView
    implementation("com.thoughtbot:expandablerecyclerview:1.3")
//    implementation("org.signal.autox:apkbuilder:1.0.3")
    // RxJava
    implementation("io.reactivex.rxjava2:rxjava:2.2.21")
    implementation("io.reactivex.rxjava2:rxandroid:2.1.1")
    // Retrofit
    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    debugImplementation("com.squareup.leakcanary:leakcanary-android:2.8.1")
    releaseImplementation("com.squareup.leakcanary:leakcanary-android-no-op:1.6.3")
    // Optional, if you use support library fragments:
    debugImplementation("com.squareup.leakcanary:leakcanary-support-fragment:1.6.3")
    implementation("com.jakewharton.retrofit:retrofit2-rxjava2-adapter:1.0.0")
    implementation("com.jakewharton.retrofit:retrofit2-kotlin-coroutines-adapter:0.9.2")
    //Glide
    implementation("com.github.bumptech.glide:glide:4.8.0") {
        exclude(group = "com.android.support")
    }
    kapt("com.github.bumptech.glide:compiler:4.14.2")
    annotationProcessor("com.github.bumptech.glide:compiler:4.14.2")
    //joda time
    implementation("net.danlew:android.joda:2.10.14")
    // Tasker Plugin
    implementation("com.twofortyfouram:android-plugin-client-sdk-for-locale:4.0.3")
    // Flurry
    implementation("com.flurry.android:analytics:13.1.0@aar")
    // tencent
    implementation("com.tencent.bugly:crashreport:4.0.0")
    api("com.tencent.tbs:tbssdk:44181")
    // MaterialDialogCommon
    implementation("com.afollestad.material-dialogs:commons:0.9.2.3") {
        exclude(group = "com.android.support")
    }
    // WorkManager
    implementation("androidx.work:work-runtime:2.8.0")
    // Android job
    implementation("com.evernote:android-job:1.4.2")
    // Optional, if you use support library fragments:
    implementation(project(":automator"))
    implementation(project(":common"))
    implementation(project(":autojs"))
    implementation(project(":apkbuilder"))
    implementation("androidx.multidex:multidex:2.0.1")

    val lifecycle_version = "2.5.0-rc01"
    // ViewModel
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:$lifecycle_version")
    // ViewModel utilities for Compose
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:$lifecycle_version")
    // Lifecycles only (without ViewModel or LiveData)
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:$lifecycle_version")
    // Saved state module for ViewModel
    implementation("androidx.lifecycle:lifecycle-viewmodel-savedstate:$lifecycle_version")
    // Annotation processor
    kapt("androidx.lifecycle:lifecycle-compiler:$lifecycle_version")
    implementation("androidx.lifecycle:lifecycle-service:$lifecycle_version")
    implementation("androidx.savedstate:savedstate-ktx:1.2.0")
    implementation("androidx.savedstate:savedstate:1.2.0")

    val ktor_version = "2.0.3"
    implementation("io.ktor:ktor-server-core:$ktor_version")
    implementation("io.ktor:ktor-server-netty:$ktor_version")
    implementation("io.ktor:ktor-server-websockets:$ktor_version")
    implementation("io.ktor:ktor-client-websockets:$ktor_version")
    implementation("io.ktor:ktor-client-okhttp:$ktor_version")
    implementation("io.ktor:ktor-client-core:$ktor_version")

    //qr scan
    implementation("io.github.g00fy2.quickie:quickie-bundled:1.5.0")
    //Fab button with menu, please do not upgrade, download dependencies will be error after upgrade
    //noinspection GradleDependency
    implementation("com.leinardi.android:speed-dial.compose:1.0.0-alpha03")
    //TextView markdown
    implementation("io.noties.markwon:core:4.6.2")
    implementation("androidx.viewpager2:viewpager2:1.1.0-beta01")
    implementation("io.coil-kt:coil-compose:2.0.0-rc03")
    implementation("androidx.webkit:webkit:1.6.0")
}
