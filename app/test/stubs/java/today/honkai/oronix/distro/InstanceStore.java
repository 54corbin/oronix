package today.honkai.oronix.distro;

import android.content.Context;

/** Each host Activity supplies its own instance and app entry. */
public interface InstanceStore {
    Instance instance();

    static Instance find(Context ctx, String id) {
        Instance inst = ((InstanceStore) ctx).instance();
        return inst.id.equals(id) ? inst : null;
    }
}
