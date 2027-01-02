/**
 * Runs tenant VMs inside a JVM process, on the core that every Atto backend shares. Start with
 * {@link dev.atto.tenancy.TenantVmHost}. {@code verification/tenant-vm-hostile-suite} attacks it. Untrusted guests are
 * refused until the Spectre tests and an outside security review have passed.
 */
package dev.atto.tenancy;
