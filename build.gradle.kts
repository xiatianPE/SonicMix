import com.github.jk1.license.render.CsvReportRenderer
import com.github.jk1.license.render.InventoryHtmlReportRenderer
import com.github.jk1.license.render.ReportRenderer

plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.1.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0" apply false
    id("com.github.jk1.dependency-license-report") version "3.1.6"
}

// Generate an auditable inventory of the exact Android release runtime dependencies.
licenseReport {
    // The plugin's Kotlin DSL expects a String path and arrays for these properties.
    outputDir = layout.buildDirectory.dir("reports/dependency-license").get().asFile.absolutePath
    projects = arrayOf(project(":app"))
    configurations = arrayOf("releaseRuntimeClasspath")
    renderers = arrayOf<ReportRenderer>(
        InventoryHtmlReportRenderer(),
        CsvReportRenderer()
    )
}
