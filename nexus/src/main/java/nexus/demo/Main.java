package nexus.demo;

import nexus.core.NexusEndpoint;
import nexus.core.SocketUdpTransport;
import nexus.web.DataStore;
import nexus.web.FileStore;
import nexus.web.MessageService;
import nexus.web.WebGateway;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class Main {

    public static void main(String[] args) {
        String bindHost = "0.0.0.0";
        int webPort = 8080;
        int clientUdpPort = 5001;
        String peerHost = "127.0.0.1";
        int peerPort = 5000;
        String mode = "SERVER";
        String dataDir = "data";

        String envWebPort = System.getenv("PORT");
        if (envWebPort != null) {
            try {
                webPort = Integer.parseInt(envWebPort);
            } catch (NumberFormatException ignored) {
            }
        }

        for (int i = 0; i < args.length; i++) {
            if ("--web-port".equals(args[i]) && i + 1 < args.length) {
                webPort = Integer.parseInt(args[++i]);
            } else if ("--bind".equals(args[i]) && i + 1 < args.length) {
                bindHost = args[++i];
            } else if ("--udp-port".equals(args[i]) && i + 1 < args.length) {
                clientUdpPort = Integer.parseInt(args[++i]);
            } else if ("--peer-ip".equals(args[i]) && i + 1 < args.length) {
                peerHost = args[++i];
            } else if ("--peer-port".equals(args[i]) && i + 1 < args.length) {
                peerPort = Integer.parseInt(args[++i]);
            } else if ("--mode".equals(args[i]) && i + 1 < args.length) {
                mode = args[++i].toUpperCase();
            } else if ("--data-dir".equals(args[i]) && i + 1 < args.length) {
                dataDir = args[++i];
            }
        }

        boolean serverMode = "SERVER".equals(mode);

        try {
            List<NexusEndpoint> backgroundPeers = new ArrayList<>();
            ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "Nexus-Demo-Peers");
                t.setDaemon(true);
                return t;
            });

            Path dataPath = Paths.get(dataDir);
            DataStore dataStore = new DataStore(dataPath);
            FileStore fileStore = new FileStore(dataStore);

            SocketUdpTransport clientTransport = new SocketUdpTransport();
            NexusEndpoint clientEndpoint = new NexusEndpoint(clientTransport);
            clientEndpoint.setPeerAddress(new InetSocketAddress(peerHost, peerPort));
            clientEndpoint.start(clientUdpPort);

            MessageService messageService = new MessageService(clientEndpoint, 500, dataStore, fileStore, serverMode);

            if (serverMode) {
                // Silent loopback NXUS UDP relay peer — acknowledges packets and verifies CRC32
                // without injecting fake bots or auto-echo messages into user conversations.
                SocketUdpTransport relayTrans = new SocketUdpTransport();
                NexusEndpoint relayPeer = new NexusEndpoint(relayTrans);
                relayPeer.setPeerAddress(new InetSocketAddress("127.0.0.1", clientUdpPort));
                relayPeer.start(peerPort);
                backgroundPeers.add(relayPeer);
            } else if ("A".equals(mode)) {
                SocketUdpTransport aliceTrans = new SocketUdpTransport();
                NexusEndpoint alice = new NexusEndpoint(aliceTrans);
                alice.setPeerAddress(new InetSocketAddress("127.0.0.1", clientUdpPort));
                alice.setIncomingMessageListener((session, message) -> {
                    scheduler.schedule(() -> {
                        try {
                            alice.sendMessage("Alice: Received '" + message + "'", status -> {
                            });
                        } catch (IOException ignored) {
                        }
                    }, 300, TimeUnit.MILLISECONDS);
                });
                alice.start(peerPort);
                backgroundPeers.add(alice);

                SocketUdpTransport bobTrans = new SocketUdpTransport();
                NexusEndpoint bob = new NexusEndpoint(bobTrans);
                bob.setPeerAddress(new InetSocketAddress("127.0.0.1", clientUdpPort));
                bob.start(5002);
                backgroundPeers.add(bob);

                SocketUdpTransport sensorTrans = new SocketUdpTransport();
                NexusEndpoint sensor = new NexusEndpoint(sensorTrans);
                sensor.setPeerAddress(new InetSocketAddress("127.0.0.1", clientUdpPort));
                sensor.start(5003);
                backgroundPeers.add(sensor);

                messageService.setSimulationSender(simCmd -> {
                    String[] parts = simCmd.split(":", 2);
                    String target = parts[0].toLowerCase();
                    String text = parts.length > 1 ? parts[1] : "Status OK";
                    try {
                        if ("bob".equals(target)) {
                            bob.sendMessage("Bob: " + text, s -> {
                            });
                        } else if ("sensor".equals(target) || "sensor-alpha".equals(target)) {
                            sensor.sendMessage("Sensor-Alpha: [Telemetry " + (int) (Math.random() * 50 + 20) + "C | 1013hPa] " + text, s -> {
                            });
                        } else {
                            alice.sendMessage("Alice: " + text, s -> {
                            });
                        }
                    } catch (IOException ignored) {
                    }
                });
            }

            WebGateway webGateway = new WebGateway(bindHost, webPort, messageService);
            webGateway.start();

            printStartupBanner(mode, bindHost, webPort, clientUdpPort, peerHost, peerPort, dataPath.toAbsolutePath().toString());

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                System.out.println("\nShutting down NEXUS system...");
                webGateway.stop();
                messageService.stop();
                clientEndpoint.stop();
                for (NexusEndpoint p : backgroundPeers) {
                    p.stop();
                }
                scheduler.shutdownNow();
                System.out.println("NEXUS shutdown complete.");
            }));

            Thread.currentThread().join();

        } catch (Exception e) {
            System.err.println("Failed to start NEXUS: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static void printStartupBanner(
            String mode,
            String bindHost,
            int webPort,
            int udpPort,
            String peerHost,
            int peerPort,
            String dataDir) {
        System.out.println("========================================================================");
        System.out.println(" NEXUS - Multi-User Messaging Server & UDP Reliability System");
        System.out.println("========================================================================");
        String modeLabel = "SERVER".equals(mode)
                ? "SERVER (Multi-User Lobby + DMs, no demo bots)"
                : ("A".equals(mode) ? "Mode A (Multi-Peer Local Demo)" : "Mode B (Two-Device Protocol)");
        System.out.println(" Operating Mode  : " + modeLabel);
        String httpPrefix = "http:" + "/" + "/";
        System.out.println(" Web Gateway     : " + httpPrefix + ("0.0.0.0".equals(bindHost) ? "localhost" : bindHost) + ":" + webPort + "/ (bind: " + bindHost + ")");
        System.out.println(" Local NEXUS UDP : Port " + udpPort + " -> " + peerHost + ":" + peerPort);
        System.out.println(" Data Directory  : " + dataDir);
        System.out.println(" Max Upload Size : 5 MB");
        System.out.println("========================================================================");

        if ("0.0.0.0".equals(bindHost)) {
            System.out.println(" Detected Network Interfaces (LAN / Hotspot / Direct Access):");
            List<String> addresses = getLocalIpv4Addresses();
            if (addresses.isEmpty()) {
                System.out.println("   (No external IPv4 interfaces detected. Use 127.0.0.1 for local testing)");
            } else {
                for (String addr : addresses) {
                    System.out.println("   Browser URL: " + httpPrefix + addr + ":" + webPort + "/");
                }
            }
            System.out.println("========================================================================");
        }
        System.out.println(" Press Ctrl+C to terminate.");
        System.out.println("========================================================================");
    }

    public static List<String> getLocalIpv4Addresses() {
        List<String> addresses = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) {
                return addresses;
            }
            while (interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (iface.isLoopback() || !iface.isUp()) {
                    continue;
                }
                Enumeration<InetAddress> inetAddresses = iface.getInetAddresses();
                while (inetAddresses.hasMoreElements()) {
                    InetAddress addr = inetAddresses.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        addresses.add(addr.getHostAddress());
                    }
                }
            }
        } catch (SocketException ignored) {
        }
        return addresses;
    }
}
