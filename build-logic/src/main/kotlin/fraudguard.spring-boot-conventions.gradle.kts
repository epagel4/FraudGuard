plugins {
    id("fraudguard.java-conventions")
    id("org.springframework.boot")
}

// Só o jar executável.
tasks.jar { enabled = false }
