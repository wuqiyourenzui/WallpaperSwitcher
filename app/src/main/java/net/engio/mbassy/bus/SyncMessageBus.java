package net.engio.mbassy.bus;

import net.engio.mbassy.bus.common.PubSubSupport;
import net.engio.mbassy.bus.error.IPublicationErrorHandler;

/**
 * Android 替身：原实现是 mbassador 的同步事件总线，靠反射扫描 @Handler 方法。
 * smbj 的列目录 / 下载 / 随机读完全不需要事件回调，这里整体空实现，
 * 既避免引入 mbassador（其反射在 R8 下会崩），也不依赖额外 jar。
 */
public class SyncMessageBus<T> implements PubSubSupport<T> {
    private final IPublicationErrorHandler errorHandler;

    public SyncMessageBus() {
        this(null);
    }

    public SyncMessageBus(IPublicationErrorHandler errorHandler) {
        this.errorHandler = errorHandler;
    }

    public IPublicationErrorHandler getErrorHandler() {
        return errorHandler;
    }

    @Override
    public void subscribe(Object listener) {
    }

    @Override
    public boolean unsubscribe(Object listener) {
        return false;
    }

    @Override
    public IMessagePublication publish(T message) {
        return null;
    }
}
