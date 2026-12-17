plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.1.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0" apply false
    id("com.github.jk1.dependency-license-report") version "3.1.6"
}

import com.github.jk1.license.render.CsvReportRenderer
import com.github.jk1.license.render.InventoryHtmlReportRenderer
import com.github.jk1.license.render.ReportRenderer

// Generate an auditable inventory of the exact Android release runtime dependencies.
licenseReport {
    // Set this explicitly: the plugin's task reads absoluteOutputDir from this value.
    outputDir = layout.buildDirectory.dir("reports/dependency-license").get().asFile
    projects = listOf(project(":app"))
    configurations = listOf("releaseRuntimeClasspath")
    renderers = arrayOf<ReportRenderer>(
        InventoryHtmlReportRenderer(),
        CsvReportRenderer()
    )
}
