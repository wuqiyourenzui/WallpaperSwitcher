package net.engio.mbassy.bus.common;

import net.engio.mbassy.bus.IMessagePublication;

/** Android 替身：事件总线接口，实现为空操作。 */
public interface PubSubSupport<T> {
    void subscribe(Object listener);

    boolean unsubscribe(Object listener);

    IMessagePublication publish(T message);
}
