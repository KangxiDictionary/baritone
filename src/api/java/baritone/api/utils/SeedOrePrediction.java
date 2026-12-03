package baritone.api.utils;

/**
 * How much to trust seed-based ore prediction.
 */
public enum SeedOrePrediction {
    /** Do not use seed-based prediction at all. */
    OFF,
    /** Only use predicted positions that agree with the blocks the client can see. */
    AUTO,
    /** Trust predicted positions even when the client block at that position does not match. */
    ALWAYS
}
