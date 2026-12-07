package com.example.sdlc.requirement.history.semantic;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Properties;

/**
 * 向量库元信息：记录建索引时用的 embedding 维度。
 *
 * 为什么需要它：向量维度由模型决定（all-MiniLM-L6-v2 = 384，bge-small-zh = 512）。
 * 换模型后旧向量文件维度不匹配，直接加载会得到垃圾相似度或运行期异常。
 * 落一个 sidecar 文件，启动时比对维度，不一致就丢弃并从归档重建。
 */
public final class VectorIndexMetaFile {

    private static final Logger log = LoggerFactory.getLogger(VectorIndexMetaFile.class);
    private static final String KEY_DIMENSIONS = "dimensions";
    private static final String SUFFIX = ".meta";

    private VectorIndexMetaFile() {}

    /** sidecar 路径：与向量文件同目录同名，加 .meta 后缀 */
    public static File of(File vectorFile) {
        return new File(vectorFile.getPath() + SUFFIX);
    }

    /** 读取建索引时的维度；文件不存在或损坏返回 null（视为不可信，需重建） */
    public static Integer readDimensions(File vectorFile) {
        File meta = of(vectorFile);
        if (!meta.exists()) return null;
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(meta.toPath())) {
            props.load(in);
            String value = props.getProperty(KEY_DIMENSIONS);
            return value == null ? null : Integer.valueOf(value.trim());
        } catch (IOException | NumberFormatException e) {
            log.warn("向量库元信息读取失败，将重建索引。file={}", meta, e);
            return null;
        }
    }

    /** 写入当前模型维度；失败只记日志，不影响检索（下次启动会重建） */
    public static void writeDimensions(File vectorFile, int dimensions) {
        File meta = of(vectorFile);
        File parent = meta.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            log.warn("向量库元信息目录创建失败。dir={}", parent);
            return;
        }
        Properties props = new Properties();
        props.setProperty(KEY_DIMENSIONS, String.valueOf(dimensions));
        try (OutputStream out = Files.newOutputStream(meta.toPath())) {
            props.store(out, "vector index meta: 建索引时的 embedding 维度");
        } catch (IOException e) {
            log.warn("向量库元信息写入失败。file={}", meta, e);
        }
    }
}
