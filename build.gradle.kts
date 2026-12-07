plugins {
    java
    application
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

application {
    mainClass.set("pl.ksef.auth.Main")
}

repositories {
    // SDK MF (pl.akmf.ksef-sdk:ksef-client) zbudowane ze źródeł: ./gradlew publishToMavenLocal
    // w repozytorium CIRFMF/ksef-client-java (tag v3.0.8) – bez tokenu GitHub (README, punkt 3).
    mavenLocal()
    mavenCentral()

    // Alternatywnie GitHub Packages – wymaga gpr.user / gpr.key w ~/.gradle/gradle.properties.

    maven {
        url = uri("https://maven.pkg.github.com/CIRFMF/ksef-client-java")
		credentials {
			username = project.findProperty("gpr.user") as String?
			password = project.findProperty("gpr.key") as String?
		}
    }
}

dependencies {
	implementation("pl.akmf.ksef-sdk:ksef-client:3.0.8")

    // YAML
    implementation("org.yaml:snakeyaml:2.2")

    // JSON output
    implementation("com.fasterxml.jackson.core:jackson-databind:2.17.1")

    // Bez implementacji SLF4J SDK wypisuje do stderr ostrzeżenie „No SLF4J providers were found”,
    // które moduł Odoo zapisuje w logu jako ERROR. slf4j-nop wyłącza logowanie SDK (wersja jak slf4j-api).
    implementation("org.slf4j:slf4j-nop:2.0.17")
}

tasks.register<Jar>("fatJar") {
    group = "build"
    description = "Assembles a runnable fat JAR for auth-wrapper GetTokens"

    archiveBaseName.set("ksef-auth")
    archiveClassifier.set("")
    archiveVersion.set("")

    manifest {
        attributes["Main-Class"] = "pl.ksef.auth.Main"
    }

    from(sourceSets.main.get().output)

    dependsOn(configurations.runtimeClasspath)

    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })

    // 🔴 KLUCZOWE – USUNIĘCIE PODPISÓW
    exclude(
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA"
    )

    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}


tasks.register<Jar>("fatJarLegacy") {
    group = "build"
    description = "Assembles a runnable fat JAR for Legacy auth-wrapper GetTokens"

    archiveBaseName.set("ksef-auth-legacy")
    archiveClassifier.set("")
    archiveVersion.set("")

    manifest {
        attributes["Main-Class"] = "pl.ksef.auth.MainLegacy"
    }

    from(sourceSets.main.get().output)

    dependsOn(configurations.runtimeClasspath)

    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })

    // 🔴 KLUCZOWE – USUNIĘCIE PODPISÓW
    exclude(
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA"
    )

    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

tasks.register<Jar>("fatJarOpenSession") {
    group = "build"
    description = "Assembles a runnable fat JAR for ONLINE session (SESSION)"

    archiveBaseName.set("ksef-open-session")
    archiveClassifier.set("")
    archiveVersion.set("")

    manifest {
        attributes["Main-Class"] = "pl.ksef.session.Session"
    }

    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)

    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })

    exclude(
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA"
    )

    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

tasks.register<Jar>("fatJarSendInvoice") {
    group = "build"
    description = "Assembles a runnable fat JAR for ONLINE Send Invoice (STATUS)"

    archiveBaseName.set("ksef-send-invoice")
    archiveClassifier.set("")
    archiveVersion.set("")

    manifest {
        attributes["Main-Class"] = "pl.ksef.invoice.Invoice"
    }

    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)

    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })

    exclude(
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA"
    )

    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

tasks.register<Jar>("fatJarCloseSession") {
    group = "build"
    description = "Assembles a runnable fat JAR for ONLINE Close session (SESSION)"

    archiveBaseName.set("ksef-close-session")
    archiveClassifier.set("")
    archiveVersion.set("")

    manifest {
        attributes["Main-Class"] = "pl.ksef.session.SessionClose"
    }

    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)

    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })

    exclude(
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA"
    )

    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

tasks.register<Jar>("fatJarCheckSessionStatus") {
    group = "build"
    description = "Assembles a runnable fat JAR for ONLINE CheckSessionStatus (SESSION)"

    archiveBaseName.set("ksef-check-status")
    archiveClassifier.set("")
    archiveVersion.set("")

    manifest {
        attributes["Main-Class"] = "pl.ksef.session.CheckSessionStatus"
    }

    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)

    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })

    exclude(
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA"
    )

    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

tasks.register<Jar>("fatJarGetReceivedInvoices") {
    group = "build"
    description = "Assembles a runnable fat JAR for querying received invoices"

    archiveBaseName.set("ksef-get-received-invoices")
    archiveClassifier.set("")
    archiveVersion.set("")

    manifest {
        attributes["Main-Class"] = "pl.ksef.invoice.GetReceivedInvoices"
    }

    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)

    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })

    exclude(
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA"
    )
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

tasks.named("build") {
    dependsOn("fatJarGetReceivedInvoices")
}

tasks.named("build") {
	dependsOn("fatJar")
	dependsOn("fatJarLegacy")
	dependsOn("fatJarOpenSession")
    dependsOn("fatJarSendInvoice")
	dependsOn("fatJarCloseSession")
	dependsOn("fatJarCheckSessionStatus")
	dependsOn("fatJarGetReceivedInvoices")
}



// Domyślny JAR (ksef-auth-wrapper.jar, bez zależności) nie jest używany przez moduł – wyłączony.
tasks.named<Jar>("jar") {
    enabled = false
}
