plugins {
    id("com.android.library") version "8.5.2"
    id("org.jetbrains.kotlin.android") version "2.1.0"
    id("maven-publish")
}

val sdkGroupId = (findProperty("tytalkGroupId") as String?)
    ?: System.getenv("GROUP")
    ?: "com.tytalk"
val sdkArtifactId = (findProperty("tytalkArtifactId") as String?) ?: "sdk"
val sdkVersion = (findProperty("tytalkVersion") as String?)
    ?: System.getenv("TYTALK_SDK_VERSION")
    ?: System.getenv("VERSION")
    ?: "1.2.1"

android {
    namespace = "com.tytalk.sdk"
    compileSdk = 34

    defaultConfig {
        minSdk = 21
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        targetSdk = 34
        unitTests.isReturnDefaultValues = true
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    // Official prebuilt Google WebRTC Android AAR (org.webrtc.*)
    api("io.github.webrtc-sdk:android:125.6422.06")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = sdkGroupId
            artifactId = sdkArtifactId
            version = sdkVersion

            afterEvaluate {
                from(components["release"])
            }

            pom {
                name.set("Tytalk Android SDK")
                description.set("Native Android WebRTC Voice & AV SDK for TyTalk Cloud (48kHz Opus, DTX, grant_required, stereo music, Bluetooth/earpiece routing)")
                url.set("https://tytalk.cc/docs#mobile-sdk")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                developers {
                    developer {
                        id.set("tytalk")
                        name.set("TyTalk Cloud")
                        email.set("contact@tytalk.cc")
                    }
                }
            }
        }
    }
    repositories {
        val gitlabUrl = (findProperty("gitlabMavenUrl") as String?)
            ?: System.getenv("GITLAB_MAVEN_URL")
            ?: run {
                val apiV4 = System.getenv("CI_API_V4_URL")
                val projectId = System.getenv("CI_PROJECT_ID")
                if (!apiV4.isNullOrBlank() && !projectId.isNullOrBlank()) {
                    "$apiV4/projects/$projectId/packages/maven"
                } else {
                    null
                }
            }

        if (!gitlabUrl.isNullOrBlank()) {
            maven {
                name = "GitLab"
                url = uri(gitlabUrl)
                credentials(HttpHeaderCredentials::class) {
                    val publishToken = System.getenv("GITLAB_PUBLISH_TOKEN")
                    val jobToken = System.getenv("CI_JOB_TOKEN")
                    val privateToken = (findProperty("gitlabPrivateToken") as String?)
                        ?: System.getenv("GITLAB_PRIVATE_TOKEN")
                    val deployToken = (findProperty("gitlabDeployToken") as String?)
                        ?: System.getenv("GITLAB_DEPLOY_TOKEN")
                    when {
                        !publishToken.isNullOrBlank() -> {
                            name = "Private-Token"
                            value = publishToken
                        }
                        !privateToken.isNullOrBlank() -> {
                            name = "Private-Token"
                            value = privateToken
                        }
                        !jobToken.isNullOrBlank() -> {
                            name = "Job-Token"
                            value = jobToken
                        }
                        !deployToken.isNullOrBlank() -> {
                            name = "Deploy-Token"
                            value = deployToken
                        }
                    }
                }
                authentication {
                    create<HttpHeaderAuthentication>("header")
                }
            }
        }
    }
}
