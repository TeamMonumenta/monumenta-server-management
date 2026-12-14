import net.minecrell.pluginyml.bukkit.BukkitPluginDescription

plugins {
	alias(libs.plugins.gradle.config)
}

repositories {
	gradlePluginPortal()
	maven("https://repo.mikeprimm.com/")
}

tasks.withType<JavaCompile> {
	options.compilerArgs.add("-Werror")
}

dependencies {
	compileOnly(libs.annotations)
	compileOnly(libs.commandapi)
	compileOnly(libs.dynmap)
	compileOnly(libs.log4j.core)
}

monumenta {
	id("MonumentaCommon")
	name("MonumentaCommon")
	paper(
		"com.playmonumenta.common.MonumentaCommonPlugin",
		BukkitPluginDescription.PluginLoadOrder.POSTWORLD,
		"1.20",
		depends = listOf("CommandAPI"),
		softDepends = listOf("dynmap")
	)
	velocity(libs.versions.velocity.get(), "com.playmonumenta.common")
	gitPrefix("monumenta-common/")
}

dependencies {
	testImplementation(libs.paperapi.test)
	testImplementation(libs.commandapi)
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

testing {
	suites {
		val test by getting(JvmTestSuite::class) {
			useJUnitJupiter(libs.versions.junit.get())
		}
	}
}

/* The full zone tests (real shards' zones, many generated cases) take a minute or more: ./gradlew :monumenta-common:zoneTest */
tasks.named<Test>("test") {
	(options as JUnitPlatformOptions).excludeTags("zones-full")
}

tasks.register<Test>("zoneTest") {
	description = "Runs all zone tests, the slow ones included"
	group = "verification"
	testClassesDirs = sourceSets["test"].output.classesDirs
	classpath = sourceSets["test"].runtimeClasspath
	useJUnitPlatform()
	filter {
		includeTestsMatching("com.playmonumenta.common.zones.*")
	}
	maxHeapSize = "2g"
}

/* Zone build and lookup timings on the test datasets: ./gradlew :monumenta-common:zoneBench [--args="composite 5"] */
tasks.register<JavaExec>("zoneBench") {
	classpath = sourceSets["test"].runtimeClasspath
	mainClass = "com.playmonumenta.common.zones.ZoneBench"
	maxHeapSize = "4g"
}
