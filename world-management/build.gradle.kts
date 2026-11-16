import net.minecrell.pluginyml.bukkit.BukkitPluginDescription

plugins {
	alias(libs.plugins.gradle.config)
}

tasks.withType<JavaCompile> {
	// TODO: revert before merge
	// options.compilerArgs.add("-Werror")
}

repositories {
	mavenLocal()
}

val nbtapi = libs.nbtapi
val annotations = libs.annotations

dependencies {
	compileOnly(libs.monumenta.common)
	compileOnly(libs.log4j.core)
	compileOnly(libs.commandapi)
	compileOnly(libs.nbtapi)
	compileOnly(project(":network-relay"))
	compileOnly(project(":redis-sync:redissync"))
}

monumenta {
	id("MonumentaWorldManagement")
	name("MonumentaWorldManagement")
	paper(
		"com.playmonumenta.worlds.paper.WorldManagementPlugin",
		BukkitPluginDescription.PluginLoadOrder.POSTWORLD,
		"26.1.2", "26.1.2.build.+",
		depends = listOf("CommandAPI", "MonumentaCommon", "MonumentaNetworkRelay", "MonumentaRedisSync"),
		// TODO: NBTAPI is actually a hard dependency. But because of the way Monumenta shades it into the mixins project,
		//  it is always available to plugins, but it can't be listed as a hard dependency or loading will fail
		softDepends = listOf("NBTAPI")
	)
	versionAdapterApi("adapter_api") {
		dependencies {
			compileOnly(nbtapi)
			compileOnly(annotations)
		}
	}
	versionAdapter("adapter_v1_20_R3", "1.20.4-R0.1-SNAPSHOT") {
		dependencies {
			compileOnly(nbtapi)
			compileOnly(annotations)
		}
	}
	versionAdapter("adapter_26_1_2", "26.1.2.build.+") {
		dependencies {
			compileOnly(nbtapi)
			compileOnly(annotations)
		}
	}
	gitPrefix("world-management/")
}
