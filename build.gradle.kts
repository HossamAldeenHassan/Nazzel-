plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}

// Surface the first Gradle failure as a GitHub annotation. The Actions web
// log is not always readable from the tools available to the maintainer,
// and an annotation with the cause chain is enough to fix compile errors.
gradle.buildFinished {
    failure?.let { error ->
        val chain = generateSequence(error) { it.cause }
            .joinToString(" <- ") { it.toString() }
            .replace("%", "%25").replace("\n", "%0A").replace("\r", "%0D")
            .take(3500)
        println("::error title=Gradle failure::$chain")
    }
}
