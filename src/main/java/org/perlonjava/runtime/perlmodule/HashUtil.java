package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.runtimetypes.*;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;

/**
 * HashUtil - provides Perl's Hash::Util functionality
 * <p>
 * This class implements hash-related utility functions, particularly
 * bucket_ratio() which is needed for hash statistics in tests.
 */
public class HashUtil extends PerlModuleBase {

    /**
     * Constructor initializes the module.
     */
    public HashUtil() {
        super("Hash::Util", false);  // false because loaded via XSLoader
    }

    /**
     * Static initializer to set up the module and register methods.
     */
    public static void initialize() {
        HashUtil hashUtil = new HashUtil();

        try {
            // Register the bucket_ratio method
            hashUtil.registerMethod("bucket_ratio", "bucket_ratio", "\\%");

            // Register other Hash::Util methods (placeholders for now)
            hashUtil.registerMethod("lock_keys", "lock_keys", "\\%@");
            hashUtil.registerMethod("unlock_keys", "unlock_keys", "\\%@");
            hashUtil.registerMethod("lock_hash", "lock_hash", "\\%");
            hashUtil.registerMethod("unlock_hash", "unlock_hash", "\\%");
            hashUtil.registerMethod("lock_hashref", "lock_hashref", "$");
            hashUtil.registerMethod("unlock_hashref", "unlock_hashref", "$");
            hashUtil.registerMethod("lock_value", "lock_value", "\\%$");
            hashUtil.registerMethod("unlock_value", "unlock_value", "\\%$");
            hashUtil.registerMethod("lock_keys_plus", "lock_keys_plus", "\\%;@");
            hashUtil.registerMethod("lock_ref_keys", "lock_keys", null);
            hashUtil.registerMethod("lock_ref_keys_plus", "lock_keys_plus", null);
            hashUtil.registerMethod("hashref_locked", "hashref_locked", null);
            hashUtil.registerMethod("hash_locked", "hash_locked", "\\%");
            hashUtil.registerMethod("hash_unlocked", "hash_unlocked", "\\%");
            hashUtil.registerMethod("legal_keys", "legal_keys", "\\%");
            hashUtil.registerMethod("all_keys", "all_keys", "\\%@@");
            hashUtil.registerMethod("hidden_keys", "hidden_keys", "\\%");
            hashUtil.registerMethod("legal_ref_keys", "legal_ref_keys", "$");
            hashUtil.registerMethod("hash_seed", "hash_seed", null);
            hashUtil.registerMethod("num_buckets", "num_buckets", "\\%");

            // Additional methods not yet implemented:
            // lock_value, unlock_value, lock_keys_plus, hash_value, 
            // bucket_info, bucket_stats, bucket_array
        } catch (NoSuchMethodException e) {
            // This should not happen if all methods are properly implemented
            System.err.println("Warning: Missing HashUtil method: " + e.getMessage());
        }
    }

    /**
     * Calculate the bucket ratio for a hash
     * Returns "used/total" where:
     * - used: number of buckets with at least one entry
     * - total: total number of buckets allocated
     */
    public static RuntimeList bucket_ratio(RuntimeArray args, int ctx) {
        if (args.size() == 0) {
            throw new IllegalArgumentException("bucket_ratio requires a hash argument");
        }

        RuntimeScalar hashRef = args.get(0);
        RuntimeHash hash;

        // Handle both direct hash and hash reference
        if (hashRef.type == RuntimeScalarType.HASHREFERENCE) {
            hash = (RuntimeHash) hashRef.value;
        } else {
            // Try to convert to hash
            hash = hashRef.hashDeref();
        }

        // Get bucket statistics
        String ratio = calculateBucketRatio(hash);
        return new RuntimeScalar(ratio).getList();
    }

    /**
     * Calculate bucket statistics for a RuntimeHash
     * <p>
     * Since RuntimeHash uses StableHashMap internally, we can get
     * the bucket ratio directly from it.
     */
    private static String calculateBucketRatio(RuntimeHash hash) {
        Map<String, RuntimeScalar> elements = hash.elements;

        // Check if it's a StableHashMap (which it should be for PLAIN_HASH)
        if (elements instanceof StableHashMap<String, RuntimeScalar> stableMap) {
            return stableMap.getBucketRatio();
        }

        // Fallback for other map types (shouldn't happen normally)
        int keyCount = elements.size();

        if (keyCount == 0) {
            // Empty hash: 0 used, but still has initial capacity
            return "0/8";
        }

        // Try to get actual HashMap capacity using reflection
        int capacity = getHashMapCapacity(elements);
        int used = estimateUsedBuckets(elements, capacity);

        return used + "/" + capacity;
    }

    /**
     * Get the actual capacity of a HashMap using reflection
     * Falls back to estimation if reflection fails
     */
    private static int getHashMapCapacity(Map<String, RuntimeScalar> map) {
        if (!(map instanceof HashMap)) {
            // Fallback for non-HashMap implementations
            return estimateCapacity(map.size());
        }

        try {
            // Try to access the internal table array to get actual capacity
            Field tableField = HashMap.class.getDeclaredField("table");
            tableField.setAccessible(true);
            Object[] table = (Object[]) tableField.get(map);

            if (table != null) {
                return table.length;
            } else {
                // HashMap not initialized yet, use default
                return 16;  // HashMap default initial capacity
            }
        } catch (Exception e) {
            // Reflection failed, fall back to estimation
            return estimateCapacity(map.size());
        }
    }

    /**
     * Estimate capacity based on key count
     * This mimics HashMap's growth pattern (powers of 2)
     */
    private static int estimateCapacity(int keyCount) {
        if (keyCount == 0) {
            return 8;  // Initial capacity for Perl hashes
        }

        // HashMap grows when load factor (0.75) is exceeded
        // Find next power of 2 >= keyCount / 0.75
        int minCapacity = (int) Math.ceil(keyCount / 0.75);
        int capacity = 8;
        while (capacity < minCapacity) {
            capacity *= 2;
        }
        return capacity;
    }

    /**
     * Estimate the number of used buckets
     * A bucket is "used" if it contains at least one entry
     */
    private static int estimateUsedBuckets(Map<String, RuntimeScalar> map, int capacity) {
        int keyCount = map.size();

        if (keyCount == 0) {
            return 0;
        }

        // For small numbers of keys, assume good distribution
        if (keyCount <= 8) {
            return keyCount;  // Each key likely in its own bucket
        }

        // For larger hashes, estimate based on hash distribution
        // This uses the formula for expected number of non-empty buckets
        // in a hash table with uniform distribution
        double loadFactor = (double) keyCount / capacity;
        double usedRatio = 1.0 - Math.exp(-loadFactor * keyCount);
        int used = (int) Math.ceil(capacity * usedRatio);

        // Ensure we don't exceed logical limits
        used = Math.min(used, keyCount);    // Can't have more used buckets than keys
        used = Math.min(used, capacity);     // Can't exceed total capacity
        used = Math.max(used, 1);           // At least 1 if we have keys

        return used;
    }

    // Placeholder implementations for other Hash::Util functions

    public static RuntimeList lock_keys(RuntimeArray args, int ctx) {
        if (args.size() == 0) return RuntimeScalarCache.scalarUndef.getList();
        RuntimeHash hash = hashArgument(args.get(0));
        lockKeys(hash, args, 1);
        return args.get(0).getList();
    }

    public static RuntimeList unlock_keys(RuntimeArray args, int ctx) {
        if (args.size() == 0) return RuntimeScalarCache.scalarUndef.getList();
        hashArgument(args.get(0)).legalHashKeys = null;
        return args.get(0).getList();
    }

    private static void lockKeys(RuntimeHash hash, RuntimeArray args, int firstKey) {
        java.util.LinkedHashSet<String> allowed = new java.util.LinkedHashSet<>();
        if (args.size() == firstKey) {
            allowed.addAll(hash.elements.keySet());
        } else {
            for (int i = firstKey; i < args.size(); i++) allowed.add(args.get(i).toString());
            for (String existing : hash.elements.keySet()) {
                if (!allowed.contains(existing)) {
                    throw new PerlCompilerException("Hash has key '" + existing + "' which is not in the new key set");
                }
            }
        }
        hash.legalHashKeys = allowed;
    }

    public static RuntimeList lock_keys_plus(RuntimeArray args, int ctx) {
        if (args.size() == 0) return RuntimeScalarCache.scalarUndef.getList();
        RuntimeHash hash = hashArgument(args.get(0));
        java.util.LinkedHashSet<String> allowed = new java.util.LinkedHashSet<>(hash.elements.keySet());
        for (int i = 1; i < args.size(); i++) allowed.add(args.get(i).toString());
        hash.legalHashKeys = allowed;
        return args.get(0).getList();
    }

    public static RuntimeList lock_value(RuntimeArray args, int ctx) {
        if (args.size() < 2) return RuntimeScalarCache.scalarUndef.getList();
        RuntimeHash hash = hashArgument(args.get(0));
        if (!hash.isHashRestricted()) {
            throw new PerlCompilerException("Cannot usefully lock values in an unlocked hash");
        }
        String key = args.get(1).toString();
        hash.validateHashKey(key, "read");
        hash.lockedHashValues = hash.lockedHashValues == null ? new java.util.HashSet<>() : hash.lockedHashValues;
        hash.lockedHashValues.add(key);
        RuntimeScalar value = hash.elements.get(key);
        if (value != null) makeScalarReadOnly(value);
        return hash.get(key).getList();
    }

    public static RuntimeList unlock_value(RuntimeArray args, int ctx) {
        if (args.size() < 2) return RuntimeScalarCache.scalarUndef.getList();
        RuntimeHash hash = hashArgument(args.get(0));
        String key = args.get(1).toString();
        if (hash.lockedHashValues != null) hash.lockedHashValues.remove(key);
        RuntimeScalar value = hash.elements.get(key);
        if (value != null) makeScalarWritable(value);
        return hash.get(key).getList();
    }

    private static void makeScalarWritable(RuntimeScalar scalar) {
        if (scalar.type == RuntimeScalarType.READONLY_SCALAR && scalar.value instanceof RuntimeScalar inner) {
            scalar.type = inner.type;
            scalar.value = inner.value;
        }
    }

    public static RuntimeList lock_hash(RuntimeArray args, int ctx) {
        if (args.size() > 0) {
            RuntimeHash hash = hashArgument(args.get(0));
            hash.legalHashKeys = new java.util.LinkedHashSet<>(hash.elements.keySet());
            hash.allHashValuesLocked = true;
            for (RuntimeScalar scalar : hash.elements.values()) {
                makeScalarReadOnly(scalar);
            }
            return args.get(0).getList();  // Return the hash reference
        }
        return RuntimeScalarCache.scalarUndef.getList();
    }

    public static RuntimeList unlock_hash(RuntimeArray args, int ctx) {
        if (args.size() > 0) {
            RuntimeHash hash = hashArgument(args.get(0));
            hash.legalHashKeys = null;
            hash.lockedHashValues = null;
            hash.allHashValuesLocked = false;
            for (RuntimeScalar scalar : hash.elements.values()) {
                if (scalar.type == RuntimeScalarType.READONLY_SCALAR
                        && scalar.value instanceof RuntimeScalar inner) {
                    scalar.type = inner.type;
                    scalar.value = inner.value;
                }
            }
            return args.get(0).getList();  // Return the hash reference
        }
        return RuntimeScalarCache.scalarUndef.getList();
    }

    private static RuntimeHash hashArgument(RuntimeScalar arg) {
        if (arg.type == RuntimeScalarType.HASHREFERENCE && arg.value instanceof RuntimeHash hash) {
            return hash;
        }
        return arg.hashDeref();
    }


    public static RuntimeList lock_hashref(RuntimeArray args, int ctx) {
        return lock_hash(args, ctx);
    }

    public static RuntimeList unlock_hashref(RuntimeArray args, int ctx) {
        return unlock_hash(args, ctx);
    }

    public static RuntimeList hashref_locked(RuntimeArray args, int ctx) {
        return new RuntimeScalar(args.size() > 0 && hashArgument(args.get(0)).isHashRestricted()).getList();
    }

    public static RuntimeList hash_locked(RuntimeArray args, int ctx) {
        if (args.size() == 0) return new RuntimeScalar(false).getList();
        RuntimeHash hash = hashArgument(args.get(0));
        return new RuntimeScalar(hash.isHashRestricted() || hash.allHashValuesLocked
                || (hash.lockedHashValues != null && !hash.lockedHashValues.isEmpty())).getList();
    }

    public static RuntimeList hash_unlocked(RuntimeArray args, int ctx) {
        if (args.size() == 0) return new RuntimeScalar(true).getList();
        RuntimeHash hash = hashArgument(args.get(0));
        boolean locked = hash.isHashRestricted() || hash.allHashValuesLocked
                || (hash.lockedHashValues != null && !hash.lockedHashValues.isEmpty());
        return new RuntimeScalar(!locked).getList();
    }

    public static RuntimeList legal_keys(RuntimeArray args, int ctx) { return keyList(args, true); }
    public static RuntimeList all_keys(RuntimeArray args, int ctx) {
        if (args.size() == 0) return new RuntimeList();
        RuntimeHash hash = hashArgument(args.get(0));
        RuntimeArray visible = outputArray(args, 1);
        RuntimeArray hidden = outputArray(args, 2);
        if (visible != null) visible.elements.clear();
        if (hidden != null) hidden.elements.clear();
        for (String key : hash.elements.keySet()) {
            if (visible != null) visible.elements.add(new RuntimeScalar(key));
        }
        if (hash.legalHashKeys != null) for (String key : hash.legalHashKeys) {
            if (!hash.elements.containsKey(key) && hidden != null) hidden.elements.add(new RuntimeScalar(key));
        }
        return args.get(0).getList();
    }
    public static RuntimeList hidden_keys(RuntimeArray args, int ctx) {
        if (args.size() == 0) return new RuntimeList();
        RuntimeHash hash = hashArgument(args.get(0));
        RuntimeArray result = new RuntimeArray();
        if (hash.legalHashKeys != null) for (String key : hash.legalHashKeys) {
            if (!hash.elements.containsKey(key)) result.elements.add(new RuntimeScalar(key));
        }
        return result.getList();
    }
    public static RuntimeList legal_ref_keys(RuntimeArray args, int ctx) { return keyList(args, true); }
    private static RuntimeArray outputArray(RuntimeArray args, int index) {
        if (index >= args.size()) return null;
        RuntimeScalar scalar = args.get(index);
        if (scalar.type == RuntimeScalarType.ARRAYREFERENCE && scalar.value instanceof RuntimeArray array) return array;
        return null;
    }
    private static RuntimeList keyList(RuntimeArray args, boolean legalOnly) {
        if (args.size() == 0) return new RuntimeList();
        RuntimeHash hash = hashArgument(args.get(0));
        RuntimeArray result = new RuntimeArray();
        if (legalOnly && hash.legalHashKeys != null) {
            for (String key : hash.legalHashKeys) result.elements.add(new RuntimeScalar(key));
        } else {
            for (String key : hash.elements.keySet()) result.elements.add(new RuntimeScalar(key));
        }
        return result.getList();
    }

    private static void makeScalarReadOnly(RuntimeScalar scalar) {
        if (scalar.type == RuntimeScalarType.READONLY_SCALAR
                || scalar instanceof RuntimeScalarReadOnly) {
            return;
        }
        RuntimeScalar inner = new RuntimeScalar();
        inner.type = scalar.type;
        inner.value = scalar.value;
        scalar.type = RuntimeScalarType.READONLY_SCALAR;
        scalar.value = inner;
    }

    public static RuntimeList hash_seed(RuntimeArray args, int ctx) {
        // Return a constant seed value for now
        return new RuntimeScalar(0).getList();
    }

    /**
     * Get the number of buckets in a hash
     * This returns just the total number of buckets (the second part of bucket_ratio)
     */
    public static RuntimeList num_buckets(RuntimeArray args, int ctx) {
        if (args.size() == 0) {
            throw new IllegalArgumentException("num_buckets requires a hash argument");
        }

        RuntimeScalar hashRef = args.get(0);
        RuntimeHash hash;

        // Handle both direct hash and hash reference
        if (hashRef.type == RuntimeScalarType.HASHREFERENCE) {
            hash = (RuntimeHash) hashRef.value;
        } else {
            // Try to convert to hash
            hash = hashRef.hashDeref();
        }

        // Get the total number of buckets
        int buckets = getNumBuckets(hash);
        return new RuntimeScalar(buckets).getList();
    }

    /**
     * Get the total number of buckets for a RuntimeHash
     */
    private static int getNumBuckets(RuntimeHash hash) {
        Map<String, RuntimeScalar> elements = hash.elements;

        // Check if it's a StableHashMap
        if (elements instanceof StableHashMap<String, RuntimeScalar> stableMap) {
            // Parse the bucket ratio to get the total buckets
            String ratio = stableMap.getBucketRatio();
            String[] parts = ratio.split("/");
            if (parts.length == 2) {
                return Integer.parseInt(parts[1]);
            }
        }

        // Fallback for other map types
        return getHashMapCapacity(elements);
    }
}
