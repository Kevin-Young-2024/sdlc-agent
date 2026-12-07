package com.example.sdlc.requirement.history.semantic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 向量库侧车元信息：维度记录必须可靠，否则重建逻辑会误判 */
class VectorIndexMetaFileTest {

    @TempDir
    Path tempDir;

    @Test
    void 写入后可读回维度() {
        File vectorFile = tempDir.resolve("vectors.json").toFile();
        VectorIndexMetaFile.writeDimensions(vectorFile, 512);

        assertEquals(512, VectorIndexMetaFile.readDimensions(vectorFile));
        assertTrue(VectorIndexMetaFile.of(vectorFile).exists(), "元信息文件应生成");
    }

    @Test
    void 元信息缺失时返回null触发重建() {
        File vectorFile = tempDir.resolve("vectors.json").toFile();
        assertNull(VectorIndexMetaFile.readDimensions(vectorFile));
    }

    @Test
    void 元信息内容损坏时返回null而不是抛异常() throws IOException {
        File vectorFile = tempDir.resolve("vectors.json").toFile();
        Files.writeString(VectorIndexMetaFile.of(vectorFile).toPath(), "dimensions=not-a-number");

        assertNull(VectorIndexMetaFile.readDimensions(vectorFile));
    }

    @Test
    void 目录不存在时自动创建() {
        File vectorFile = tempDir.resolve("nested/dir/vectors.json").toFile();
        VectorIndexMetaFile.writeDimensions(vectorFile, 384);

        assertEquals(384, VectorIndexMetaFile.readDimensions(vectorFile));
    }
}
