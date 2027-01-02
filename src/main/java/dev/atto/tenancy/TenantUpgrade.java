package dev.atto.tenancy;

/**
 * What an upgrade did.
 *
 * @param codeGeneration 1 for the guest that the tenant was opened with, and one more with each upgrade
 * @param switched actors that now run the new code
 * @param left actors without state to take over, as main. They run the old code until they end
 */
public record TenantUpgrade(long codeGeneration, long switched, long left) {}
