package com.example.sdlc;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.io.File;

@SpringBootApplication
@EnableScheduling
public class SdlcAgentApplication {

    public static void main(String[] args) {
        configureDjlNativeLibrary();
        SpringApplication.run(SdlcAgentApplication.class, args);
    }

    /**
     * 修复 Windows 上 DJL 0.36 的 tokenizer native 库加载 bug。
     *
     * DJL 自带的 copyJniLibrary 在 Windows 上会抛 "Unexpected flavor: cpu" /
     * AccessDeniedException。绕过方式是设置 RUST_LIBRARY_PATH 直接指向 tokenizers.dll。
     * 项目内已随仓库附带该 native 库（models/djl-native/），这里自动设置，用户无需手动 export。
     */
    private static void configureDjlNativeLibrary() {
        // 尊重外部显式配置
        if (System.getProperty("RUST_LIBRARY_PATH") != null
                || System.getenv("RUST_LIBRARY_PATH") != null) {
            return;
        }
        File dll = new File("models/djl-native/tokenizers.dll");
        if (dll.exists()) {
            System.setProperty("RUST_LIBRARY_PATH", dll.getAbsolutePath());
        }
        // 语义功能关闭时（如测试）无需 native 库，上面设置也无害
    }
}
