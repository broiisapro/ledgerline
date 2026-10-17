// Root build file: plugin aliases only. Every module applies the convention
// plugins it needs; there is no shared configuration here.
plugins {
    alias(libs.plugins.ll.java) apply false
    alias(libs.plugins.ll.spring.app) apply false
    alias(libs.plugins.ll.integration.test) apply false
    alias(libs.plugins.ll.property.test) apply false
    alias(libs.plugins.spring.boot) apply false
}
