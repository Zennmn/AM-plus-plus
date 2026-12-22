plugins { id("com.android.library") }
android {
    namespace = "dev.amenhancer.host.api"
    compileSdk = 37
    defaultConfig { minSdk = 26 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies {
    api(project(":core"))
    compileOnly(project(":lyrics")) { isTransitive = false }
    testImplementation("junit:junit:4.13.2")
}
