package xzy.fz.monitor;

import static org.junit.jupiter.api.Assertions.*;

import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ProcessResolverTest {
  @Test
  void linuxCommandBuildsSortedPortFilterAndSafeFallbacks() {
    assertEquals(
        List.of("ss", "-H", "-n", "-t", "-p", "dport = :8380"),
        ProcessResolver.linuxCommand(List.of(8380)));
    assertEquals(
        List.of("ss", "-H", "-n", "-t", "-p", "( dport = :1080 or dport = :8380 )"),
        ProcessResolver.linuxCommand(List.of(8380, 1080, 8380)));
    assertEquals(List.of("ss", "-H", "-n", "-t", "-p"), ProcessResolver.linuxCommand(List.of()));
    assertEquals(
        List.of("ss", "-H", "-n", "-t", "-p"), ProcessResolver.linuxCommand(List.of(0, 70000)));
    assertEquals(
        List.of("ss", "-H", "-n", "-t", "-p"),
        ProcessResolver.linuxCommand(IntStream.rangeClosed(1000, 1032).boxed().toList()));
  }

  @Test
  void listenerPortsExtractsDistinctValidPortsOrFallsBackWhenAnyPortInvalid() {
    EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
    try {
      Monitor.Client c1 =
          new Monitor.Client(
              "1",
              new Monitor.Endpoint("127.0.0.1", 50001),
              new Monitor.Endpoint("127.0.0.1", 8380),
              channel);
      Monitor.Client c2 =
          new Monitor.Client(
              "2",
              new Monitor.Endpoint("127.0.0.1", 50002),
              new Monitor.Endpoint("127.0.0.1", 1080),
              channel);
      ProcessResolver.Pending p1 =
          new ProcessResolver.Pending(
              c1, new ProcessResolver.SocketPair(c1.source, c1.listener), 100L);
      ProcessResolver.Pending p2 =
          new ProcessResolver.Pending(
              c2, new ProcessResolver.SocketPair(c2.source, c2.listener), 100L);
      assertEquals(Set.of(1080, 8380), ProcessResolver.listenerPorts(List.of(p1, p2)));

      Monitor.Client unknownPort =
          new Monitor.Client(
              "3",
              new Monitor.Endpoint("127.0.0.1", 50003),
              new Monitor.Endpoint("127.0.0.1", 0),
              channel);
      ProcessResolver.Pending pInvalid =
          new ProcessResolver.Pending(
              unknownPort,
              new ProcessResolver.SocketPair(unknownPort.source, unknownPort.listener),
              100L);
      assertEquals(Set.of(), ProcessResolver.listenerPorts(List.of(p1, pInvalid)));
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  @Test
  void indexOwnersPreNormalizesAddressesFiltersPortsAndPreservesMultiOwnerCollisions() {
    List<ProcessResolver.Owner> owners =
        List.of(
            // IPv4-mapped IPv6 should normalize to 127.0.0.1
            new ProcessResolver.Owner(
                new Monitor.Endpoint("::ffff:127.0.0.1", 51000),
                new Monitor.Endpoint("[::ffff:127.0.0.1]", 8380),
                101,
                "curl"),
            // Windows IPv6 scope %0 and bracketed IPv6 should normalize to the same key
            new ProcessResolver.Owner(
                new Monitor.Endpoint("0:0:0:0:0:0:0:1%0", 51001),
                new Monitor.Endpoint("[::1]", 1080),
                102,
                null),
            // Shared socket across parent/child processes
            new ProcessResolver.Owner(
                new Monitor.Endpoint("127.0.0.1", 51002),
                new Monitor.Endpoint("127.0.0.1", 8380),
                201,
                "parent"),
            new ProcessResolver.Owner(
                new Monitor.Endpoint("127.0.0.1", 51002),
                new Monitor.Endpoint("127.0.0.1", 8380),
                202,
                "child"),
            // Unrelated remote port should be skipped before indexing
            new ProcessResolver.Owner(
                new Monitor.Endpoint("127.0.0.1", 51003),
                new Monitor.Endpoint("127.0.0.1", 443),
                301,
                "ssh"));

    Map<ProcessResolver.SocketPair, List<ProcessResolver.Owner>> index =
        ProcessResolver.indexOwners(owners, Set.of(1080, 8380));

    assertEquals(3, index.size());

    var mappedKey =
        new ProcessResolver.SocketPair(
            ProcessResolver.normalizeEndpoint(new Monitor.Endpoint("127.0.0.1", 51000)),
            ProcessResolver.normalizeEndpoint(new Monitor.Endpoint("127.0.0.1", 8380)));
    assertEquals(1, index.get(mappedKey).size());
    assertEquals(101, index.get(mappedKey).getFirst().pid());

    var ipv6Key =
        new ProcessResolver.SocketPair(
            ProcessResolver.normalizeEndpoint(new Monitor.Endpoint("[::1]", 51001)),
            ProcessResolver.normalizeEndpoint(new Monitor.Endpoint("0:0:0:0:0:0:0:1", 1080)));
    assertEquals(1, index.get(ipv6Key).size());
    assertEquals(102, index.get(ipv6Key).getFirst().pid());

    var sharedKey =
        new ProcessResolver.SocketPair(
            new Monitor.Endpoint("127.0.0.1", 51002), new Monitor.Endpoint("127.0.0.1", 8380));
    assertEquals(2, index.get(sharedKey).size());

    var unrelatedKey =
        new ProcessResolver.SocketPair(
            new Monitor.Endpoint("127.0.0.1", 51003), new Monitor.Endpoint("127.0.0.1", 443));
    assertFalse(index.containsKey(unrelatedKey));
  }
}
