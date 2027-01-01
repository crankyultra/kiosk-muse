pluginManagement {
    repositories {
        maven("http://127.0.0.1:18092/google") { isAllowInsecureProtocol = true }
        maven("http://127.0.0.1:18092/maven") { isAllowInsecureProtocol = true }
        maven("http://127.0.0.1:18092/plugins") { isAllowInsecureProtocol = true }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("http://127.0.0.1:18092/google") { isAllowInsecureProtocol = true }
        maven("http://127.0.0.1:18092/maven") { isAllowInsecureProtocol = true }
        maven("http://127.0.0.1:18092/jitpack") {
            isAllowInsecureProtocol = true
            content { includeGroup("com.github.nuitsjp.muse-gadget-android") }
        }
    }
}
rootProject.name = "echo-muse"
include(":app")
