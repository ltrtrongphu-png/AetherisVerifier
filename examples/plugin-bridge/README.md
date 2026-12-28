# Nối plugin của bạn với AetherisVerifier

`paper-plugin.yml` của plugin:

    dependencies:
      server:
        AetherisVerifier:
          load: BEFORE
          required: false
          join-classpath: true

Gradle: `compileOnly(files("libs/AetherisVerifier-3.1.0.jar"))`. Không đóng gói (shade) API vào JAR plugin.

Sao chép `VerifierBridge.java`, và chỉ tạo nó sau khi kiểm `isPluginEnabled("AetherisVerifier")`.
Trong lớp chính, không khai báo trường hay tham số nào có kiểu thuộc `dev.trongphu.verifier.api`.
