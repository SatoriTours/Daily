plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.sqldelight)
    alias(libs.plugins.kotlinxSerialization)
}

// Generate from the same .sq inputs as SQLDelight. Virtual-table columns/shadows
// remain covered by validateColumns, not by the secondary-object repair contract.
val generateSchemaObjects by tasks.registering {
    inputs.files(fileTree("src/commonMain/sqldelight") { include("**/*.sq") })
    outputs.dir(layout.buildDirectory.dir("generated/schemaObjects"))
    doLast {
        val create = Regex("""(?im)^\s*CREATE\s+(?:UNIQUE\s+)?(TABLE|INDEX|TRIGGER|VIEW)\s+(?:IF NOT EXISTS\s+)?(\w+)""")
        val names = inputs.files.flatMap { file ->
            create.findAll(file.readText()).map { it.groupValues[1].lowercase() + ":" + it.groupValues[2] }.toList()
        }.toSortedSet()
        check(names.isNotEmpty())
        outputs.files.singleFile.resolve("GeneratedSchemaObjects.kt").writeText(
            "package com.dailysatori.service.migration\n\ninternal val requiredSchemaObjects = setOf(\n" +
                names.joinToString("\n") { "    \"$it\"," } + "\n)\n"
        )
    }
}

kotlin {
    androidTarget {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    sourceSets {
        commonMain { kotlin.srcDir(generateSchemaObjects) }
        commonMain.dependencies {
            api(project(":bookkeeping"))
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.sqldelight.runtime)
            implementation(libs.sqldelight.coroutines.extensions)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.client.logging)
            implementation(libs.ktor.serialization.json)
            implementation(libs.koin.core)
            implementation(libs.kermit)
            implementation(libs.kaml)
            implementation(libs.koog.agents.core)
            implementation(libs.koog.agents.snapshot)
            implementation(libs.koog.agents.event.handler)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.ktor.client.mock)
        }
        androidMain.dependencies {
            implementation(libs.jsoup)
            implementation(libs.sqldelight.android.driver)
            api(libs.sqlcipher.android)
            implementation(libs.androidx.documentfile)
            implementation(libs.ktor.client.okhttp)
            implementation(libs.langchain4j.open.ai)
            implementation(libs.langchain4j.anthropic)
            implementation(libs.langchain4j.google.ai.gemini)
            implementation("dev.langchain4j:langchain4j-http-client-okhttp:${libs.versions.langchain4j.http.client.okhttp.get()}") {
                exclude(group = "com.squareup.okhttp3", module = "okhttp-jvm")
            }
        }
        androidUnitTest.dependencies {
            implementation(libs.sqldelight.sqlite.driver)
        }
    }
}

android {
    namespace = "com.dailysatori.shared"
    compileSdk = 37
    defaultConfig {
        minSdk = 26
    }
    buildFeatures {
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

sqldelight {
    databases {
        create("DailySatoriDatabase") {
            packageName.set("com.dailysatori.shared.db")
            dialect(libs.sqldelight.sqlite.dialect)
        }
    }
}
