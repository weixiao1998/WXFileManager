package dev.weixiao.wxfilemanager;

import android.content.Context;

import androidx.annotation.NonNull;

import com.bumptech.glide.Glide;
import com.bumptech.glide.GlideBuilder;
import com.bumptech.glide.Registry;
import com.bumptech.glide.annotation.GlideModule;
import com.bumptech.glide.load.engine.cache.DiskLruCacheFactory;
import com.bumptech.glide.module.AppGlideModule;

import java.io.InputStream;

import dev.weixiao.wxfilemanager.model.FileModel;
import dev.weixiao.wxfilemanager.utils.CacheManager;
import dev.weixiao.wxfilemanager.utils.VideoThumbModelLoader;

/**
 * Glide 的全局配置由 Java 注解处理器生成发现类；Kotlin 源码不参与该处理器。
 */
@GlideModule
public final class WXGlideModule extends AppGlideModule {

    @Override
    public void applyOptions(@NonNull Context context, @NonNull GlideBuilder builder) {
        builder.setDiskCache(new DiskLruCacheFactory(
                context.getCacheDir().getAbsolutePath(),
                CacheManager.GLIDE_CACHE_DIR,
                100L * 1024 * 1024
        ));
    }

    @Override
    public void registerComponents(
            @NonNull Context context,
            @NonNull Glide glide,
            @NonNull Registry registry
    ) {
        registry.append(FileModel.class, InputStream.class, new VideoThumbModelLoader.Factory(context));
    }

    @Override
    public boolean isManifestParsingEnabled() {
        return false;
    }
}
