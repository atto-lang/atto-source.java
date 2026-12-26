package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetAddress;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
final class VmNioTcpListenerTest {
    private static <T> T awaitDrained(OresFuture<T> future) throws Exception {
        CountDownLatch drained = new CountDownLatch(1);
        future.whenNotificationsDrainedRuntime(drained::countDown);
        T value = future.get(5, TimeUnit.SECONDS);
        assertTrue(drained.await(5, TimeUnit.SECONDS),
                "terminal value is not a physical notification-drain receipt");
        return value;
    }

    @Test
    void twoVmOwnedListenersShareOneSelectorAndEcho() throws Exception {
        OresVM vm = OresVM.create(Runnable::run);
        VmNioTcpListener first =
                vm.openNioTcpLoopback(0, 16, 4, 16);
        VmNioTcpListener second =
                vm.openNioTcpLoopback(0, 16, 4, 16);
        try {
            assertEquals(2, vm.nioTcpListenerCount());
            assertEquals(0, vm.nioReactorCount(),
                    "opening listeners must not create selector threads");

            OresFuture<VmNioTcpListener.Connection> firstAccept =
                    first.acceptAsync();
            OresFuture<VmNioTcpListener.Connection> secondAccept =
                    second.acceptAsync();

            try (Socket peer1 = new Socket(
                         InetAddress.getByName("127.0.0.1"), first.localPort());
                 Socket peer2 = new Socket(
                         InetAddress.getByName("127.0.0.1"), second.localPort())) {
                peer1.setSoTimeout(3_000);
                peer2.setSoTimeout(3_000);

                VmNioTcpListener.Connection server1 =
                        awaitDrained(firstAccept);
                VmNioTcpListener.Connection server2 =
                        awaitDrained(secondAccept);
                try {
                    peer1.getOutputStream().write(71);
                    assertEquals(
                            List.of(71L),
                            awaitDrained(server1.readBytesAsync(64)));
                    assertEquals(
                            1,
                            awaitDrained(server1.writeBytesAsync(List.of(72L))));
                    assertEquals(72, peer1.getInputStream().read());

                    peer2.getOutputStream().write(73);
                    assertEquals(
                            List.of(73L),
                            awaitDrained(server2.readBytesAsync(64)));
                    assertEquals(
                            1,
                            awaitDrained(server2.writeBytesAsync(List.of(74L))));
                    assertEquals(74, peer2.getInputStream().read());

                    assertEquals(0, vm.nioReactorCount(),
                            "all VM listeners must share the carrier-owned selector");
                } finally {
                    server1.closeAsync().get(5, TimeUnit.SECONDS);
                    server2.closeAsync().get(5, TimeUnit.SECONDS);
                }
            }

            first.closeAsync().get(5, TimeUnit.SECONDS);
            second.closeAsync().get(5, TimeUnit.SECONDS);
            assertTrue(first.isTerminated());
            assertTrue(second.isTerminated());
            assertEquals(0, vm.nioTcpListenerCount());
        } finally {
            first.close();
            second.close();
            vm.close();
        }
    }

    @Test
    void cancelledAcceptReleasesReadinessLeaseAndDoesNotConsumeNextPeer()
            throws Exception {
        OresVM vm = OresVM.create(Runnable::run);
        VmNioTcpListener listener =
                vm.openNioTcpLoopback(0, 8, 1, 4);
        try {
            OresFuture<VmNioTcpListener.Connection> abandoned =
                    listener.acceptAsync();
            assertTrue(abandoned.cancel(false));
            assertTrue(vm.nioReadiness().awaitIdle(5, TimeUnit.SECONDS));
            assertEquals(0, listener.pendingOperations());

            OresFuture<VmNioTcpListener.Connection> armed =
                    listener.acceptAsync();
            try (Socket peer = new Socket(
                    InetAddress.getByName("127.0.0.1"),
                    listener.localPort())) {
                VmNioTcpListener.Connection accepted =
                        awaitDrained(armed);
                accepted.closeAsync().get(5, TimeUnit.SECONDS);
            }

            listener.closeAsync().get(5, TimeUnit.SECONDS);
            assertTrue(listener.isTerminated());
        } finally {
            listener.close();
            vm.close();
        }
    }

    @Test
    void connectionIsSingleOperationUntilCancellationRetiresItsWatch()
            throws Exception {
        OresVM vm = OresVM.create(Runnable::run);
        VmNioTcpListener listener =
                vm.openNioTcpLoopback(0, 8, 1, 4);
        try {
            OresFuture<VmNioTcpListener.Connection> accepting =
                    listener.acceptAsync();
            try (Socket peer = new Socket(
                    InetAddress.getByName("127.0.0.1"),
                    listener.localPort())) {
                peer.setSoTimeout(3_000);
                VmNioTcpListener.Connection connection =
                        awaitDrained(accepting);

                OresFuture<List<Long>> pending =
                        connection.readBytesAsync(1);
                OresFuture<Integer> denied =
                        connection.writeBytesAsync(List.of(17L));
                ExecutionException failure = assertThrows(
                        ExecutionException.class,
                        () -> denied.get(2, TimeUnit.SECONDS));
                assertInstanceOf(IllegalStateException.class,
                        failure.getCause());

                assertTrue(pending.cancel(false));
                assertTrue(vm.nioReadiness().awaitIdle(
                        5, TimeUnit.SECONDS));

                long deadline =
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (listener.pendingOperations() != 0
                        && System.nanoTime() < deadline) {
                    Thread.sleep(1);
                }
                assertEquals(0, listener.pendingOperations());

                assertEquals(
                        1,
                        awaitDrained(connection.writeBytesAsync(List.of(18L))));
                assertEquals(18, peer.getInputStream().read());
                connection.closeAsync().get(5, TimeUnit.SECONDS);
            }
        } finally {
            listener.close();
            vm.close();
        }
    }

    @Test
    void vmCloseRevokesPendingSocketWorkAndRetiresDescriptors()
            throws Exception {
        OresVM vm = OresVM.create(Runnable::run);
        VmNioTcpListener listener =
                vm.openNioTcpLoopback(0, 8, 1, 4);
        OresFuture<List<Long>> pendingRead;
        try (Socket peer = new Socket(
                InetAddress.getByName("127.0.0.1"),
                listener.localPort())) {
            OresFuture<VmNioTcpListener.Connection> accepting =
                    listener.acceptAsync();
            VmNioTcpListener.Connection connection =
                    awaitDrained(accepting);
            pendingRead = connection.readBytesAsync(1);

            vm.close();

            assertTrue(listener.isTerminated());
            assertEquals(0, listener.pendingOperations());
            assertEquals(0, vm.nioReactorCount());
            assertEquals(0, vm.nioTcpListenerCount());
            assertThrows(CancellationException.class,
                    () -> pendingRead.get(2, TimeUnit.SECONDS));
        } finally {
            listener.close();
            vm.close();
        }
    }

    @Test
    void byteAndListenerBoundsFailClosedWithoutOperationLeak()
            throws Exception {
        OresVM vm = OresVM.create(Runnable::run);
        assertThrows(
                IllegalArgumentException.class,
                () -> vm.openNioTcpLoopback(-1, 8, 1, 4));

        VmNioTcpListener listener =
                vm.openNioTcpLoopback(0, 8, 1, 4);
        try {
            OresFuture<VmNioTcpListener.Connection> accepting =
                    listener.acceptAsync();
            try (Socket peer = new Socket(
                    InetAddress.getByName("127.0.0.1"),
                    listener.localPort())) {
                VmNioTcpListener.Connection connection =
                        awaitDrained(accepting);

                ExecutionException readFailure = assertThrows(
                        ExecutionException.class,
                        () -> connection.readBytesAsync(0)
                                .get(2, TimeUnit.SECONDS));
                assertInstanceOf(
                        IllegalArgumentException.class,
                        readFailure.getCause());

                ExecutionException writeFailure = assertThrows(
                        ExecutionException.class,
                        () -> connection.writeBytesAsync(
                                List.of(0L, 256L))
                                .get(2, TimeUnit.SECONDS));
                assertInstanceOf(
                        IllegalArgumentException.class,
                        writeFailure.getCause());
                assertEquals(0, listener.pendingOperations());

                connection.closeAsync().get(5, TimeUnit.SECONDS);
            }
        } finally {
            listener.close();
            vm.close();
        }
    }

    @Test
    void acceptTerminalValueDoesNotReturnCreditBeforeNotificationDrain() throws Exception {
        OresVM vm = OresVM.create(Runnable::run);
        VmNioTcpListener listener = vm.openNioTcpLoopback(0, 8, 1, 1);
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        CountDownLatch drained = new CountDownLatch(1);
        try {
            OresFuture<VmNioTcpListener.Connection> accepting = listener.acceptAsync();
            accepting.whenCompleteRuntime((value, failure) -> {
                callbackEntered.countDown();
                try {
                    releaseCallback.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            accepting.whenNotificationsDrainedRuntime(drained::countDown);
            try (Socket peer = new Socket(InetAddress.getByName("127.0.0.1"),
                    listener.localPort())) {
                try {
                    assertTrue(callbackEntered.await(5, TimeUnit.SECONDS));
                    var connection = accepting.get(5, TimeUnit.SECONDS);
                    assertEquals(1, listener.pendingOperations());
                    assertEquals(1, drained.getCount());
                    var denial = assertThrows(ExecutionException.class,
                            () -> connection.writeBytesAsync(List.of(71L))
                                    .get(2, TimeUnit.SECONDS));
                    assertInstanceOf(RejectedExecutionException.class, denial.getCause());
                    releaseCallback.countDown();
                    assertTrue(drained.await(5, TimeUnit.SECONDS));
                    assertEquals(0, listener.pendingOperations());
                    peer.setSoTimeout(3000);
                    assertEquals(1, awaitDrained(connection.writeBytesAsync(List.of(72L))));
                    assertEquals(72, peer.getInputStream().read());
                    connection.closeAsync().get(5, TimeUnit.SECONDS);
                } finally {
                    releaseCallback.countDown();
                }
            }
        } finally {
            releaseCallback.countDown();
            listener.close();
            vm.close();
        }
    }

    @Test
    void listenerCloseCallbackObservesRetiredVmInventory() throws Exception {
        OresVM vm = OresVM.create(Runnable::run);
        VmNioTcpListener listener = vm.openNioTcpLoopback(0, 8, 1, 4);
        try {
            // A pending socket read prevents close publication until the
            // notification drain. Attach the close observer before releasing
            // that drain, so it executes at actual terminal publication.
            var accepting = listener.acceptAsync();
            try (Socket peer = new Socket(InetAddress.getByName("127.0.0.1"),
                    listener.localPort())) {
                var connection = awaitDrained(accepting);
                var pending = connection.readBytesAsync(1);
                CountDownLatch entered = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                pending.whenCompleteRuntime((value, failure) -> {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
                try {
                    peer.getOutputStream().write(42);
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    var closed = listener.closeAsync();
                    assertFalse(closed.isDone());
                    java.util.concurrent.CompletableFuture<Integer> observed =
                            new java.util.concurrent.CompletableFuture<>();
                    closed.whenCompleteRuntime((value, failure) -> {
                        if (failure != null) observed.completeExceptionally(failure);
                        else observed.complete(vm.nioTcpListenerCount());
                    });
                    release.countDown();
                    assertEquals(0, observed.get(5, TimeUnit.SECONDS));
                    awaitDrained(closed);
                    assertTrue(listener.isTerminated());
                } finally {
                    release.countDown();
                }
            }
        } finally {
            listener.close();
            vm.close();
        }
    }

}
