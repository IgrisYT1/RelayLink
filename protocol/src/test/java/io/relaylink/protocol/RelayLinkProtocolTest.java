package io.relaylink.protocol;

import static io.relaylink.protocol.HostGate.Decision.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class RelayLinkProtocolTest {

    private CompletableFuture<HostGate.Decision> knock(HostGate gate, String name, String secret, boolean online, int count) {
        byte[] nonce = HostGate.newNonce();
        return gate.request(name, nonce, Proof.answer(secret, nonce, name), online, count);
    }

    @Test
    void inviteCodeRoundTripsCloudDirectAndHybrid() {
        String secret = InviteCode.newSecret();
        InviteCode cloudOnly = InviteCode.cloudOnly(secret, "calm-fox.e4mc.link");
        InviteCode cloudRegion = InviteCode.cloudOnly(secret, "brave-wolf.sg.e4mc.link");
        InviteCode direct = InviteCode.directOnly(secret, "192.168.1.42", 54321);
        InviteCode ipv6 = InviteCode.directOnly(secret, "[::1]", 25565);
        InviteCode hybrid = InviteCode.cloudHybrid(secret, "brave-wolf.sg.e4mc.link", "192.168.1.5", 54321);

        assertEquals(cloudOnly, InviteCode.decode("Hey join! " + cloudOnly.encode() + "!").orElseThrow());
        assertEquals(cloudRegion, InviteCode.decode(cloudRegion.encode()).orElseThrow());
        assertEquals(direct, InviteCode.decode(direct.encode()).orElseThrow());
        assertEquals(ipv6, InviteCode.decode("Direct: " + ipv6.encode()).orElseThrow());
        assertEquals(hybrid, InviteCode.decode(hybrid.formatShareMessage("CloudWorld", "Host", "Member")).orElseThrow());

        assertTrue(InviteCode.decode("").isEmpty());
        assertTrue(InviteCode.decode("OLD-AAAAAAAAAAAAAAAA@invalid.local").isEmpty());
        assertTrue(InviteCode.decode("RL-short@d:1.2.3.4:25565").isEmpty());
        assertTrue(InviteCode.decode("RL-" + secret + "@d:1.2.3.4:99999").isEmpty());
    }

    @Test
    void multiRouteInviteCodeRoundTripsAndDeduplicates() {
        String secret = InviteCode.newSecret();
        InviteCode multi = InviteCode.withRoutes(
                secret,
                "brave-wolf.sg.e4mc.link",
                List.of(
                        new InviteCode.DirectEndpoint("192.168.1.5", 54321),
                        new InviteCode.DirectEndpoint("2405:201::1", 54321),
                        new InviteCode.DirectEndpoint("192.168.1.5", 54321),
                        new InviteCode.DirectEndpoint("203.0.113.9", 54321)));
        assertEquals(3, multi.directEndpoints().size());
        assertEquals("[2405:201::1]", multi.directEndpoints().get(1).host());
        InviteCode decoded = InviteCode.decode(multi.formatShareMessage("LowPing", "Host", "Member")).orElseThrow();
        assertEquals(multi, decoded);
        assertEquals("192.168.1.5", decoded.directHost());
        assertEquals(54321, decoded.directPort());
    }

    @Test
    void singleUseInviteAcceptsOneAndRotatesPrimary() {
        HostGate gate = new HostGate("Host");
        String initial = gate.secret();
        var playerOne = knock(gate, "PlayerOne", initial, false, 1);
        var playerTwo = knock(gate, "PlayerTwo", initial, false, 1);

        assertFalse(playerOne.isDone());
        assertFalse(playerTwo.isDone());
        assertEquals(List.of("PlayerOne", "PlayerTwo"), gate.pending());

        gate.accept("PlayerOne");
        assertEquals(ALLOWED, playerOne.join());
        assertEquals(ID_USED, playerTwo.join());
        assertNotEquals(initial, gate.secret());
        assertEquals(ID_USED, knock(gate, "PlayerThree", initial, false, 2).join());
    }

    @Test
    void multiUseFriendLockedAndExpiringInvitesWork() {
        HostPermissions perms = new HostPermissions();
        InviteManager invites = new InviteManager();
        HostGate gate = new HostGate("Host", perms, invites, n -> false, n -> false, n -> false);

        InviteRecord multi = invites.create("Party", "Host", 2, 60_000L, Permission.Role.MEMBER, "");
        perms.setAutoAcceptValidInvites(true);
        assertEquals(ALLOWED, knock(gate, "P1", multi.secret, false, 1).join());
        assertEquals(ALLOWED, knock(gate, "P2", multi.secret, false, 2).join());
        assertEquals(ID_USED, knock(gate, "P3", multi.secret, false, 3).join());
        assertEquals(Permission.Role.MEMBER, perms.roleOf("P1"));

        InviteRecord locked = invites.createForFriend("Host", "VipUser", Permission.Role.TRUSTED, 60_000L);
        assertEquals(INVITE_WRONG_RECIPIENT, knock(gate, "Stranger", locked.secret, false, 3).join());
        var vipReq = knock(gate, "VipUser", locked.secret, false, 3);
        gate.accept("VipUser");
        assertEquals(ALLOWED, vipReq.join());
        assertEquals(Permission.Role.TRUSTED, perms.roleOf("VipUser"));

        InviteRecord revoked = invites.create("Temp", "Host", 5, 60_000L, Permission.Role.GUEST, "");
        assertTrue(invites.revoke(revoked.id));
        assertEquals(ID_USED, knock(gate, "Late", revoked.secret, false, 3).join());
    }

    @Test
    void enforces100PlayerCapAndReservedSlots() {
        HostPermissions perms = new HostPermissions();
        perms.setMaxPlayers(100);
        perms.setReservedSlots(2);
        perms.setRole("ModPlayer", Permission.Role.MODERATOR);
        InviteManager invites = new InviteManager();
        HostGate gate = new HostGate("Host", perms, invites, n -> false, n -> false, n -> false);
        InviteRecord open = invites.create("Open", "Host", 0, 0L, Permission.Role.GUEST, "");

        var req97 = knock(gate, "Guest97", open.secret, false, 97);
        assertFalse(req97.isDone());
        gate.deny("Guest97");
        assertEquals(DENIED, req97.join());

        assertEquals(SERVER_FULL, knock(gate, "Guest98", open.secret, false, 98).join());
        var modReq = knock(gate, "ModPlayer", open.secret, false, 98);
        assertFalse(modReq.isDone());
        gate.accept("ModPlayer");
        assertEquals(ALLOWED, modReq.join());

        assertEquals(SERVER_FULL, knock(gate, "ModPlayer", Proof.rejoinKey(open.secret, "ModPlayer"), false, 100).join());
    }

    @Test
    void enforcesTrustedAutoAcceptBansBlocksFriendsOnlyAndRejoin() {
        Set<String> trusted = new HashSet<>(Set.of("TrustedFriend"));
        Set<String> blocked = new HashSet<>(Set.of("Troll"));
        HostPermissions perms = new HostPermissions();
        perms.setAutoAcceptTrusted(true);
        InviteManager invites = new InviteManager();
        HostGate gate = new HostGate("Host", perms, invites, trusted::contains, blocked::contains, trusted::contains);

        String secret = gate.secret();
        assertEquals(ALLOWED, knock(gate, "TrustedFriend", secret, false, 1).join());

        String rejoinKey = Proof.rejoinKey(secret, "TrustedFriend");
        assertEquals(ALLOWED, knock(gate, "TrustedFriend", rejoinKey, false, 1).join());
        assertEquals(WRONG_ID, knock(gate, "Imposter", rejoinKey, false, 1).join());

        gate.forget("TrustedFriend");
        assertEquals(WRONG_ID, knock(gate, "TrustedFriend", rejoinKey, false, 1).join());

        assertEquals(BLOCKED, knock(gate, "Troll", gate.secret(), false, 1).join());
        perms.ban("Griefer", "No griefing", 0L);
        assertEquals(BANNED, knock(gate, "Griefer", gate.secret(), false, 1).join());

        perms.setFriendOnlyMode(true);
        assertEquals(DENIED, knock(gate, "RandomUser", gate.secret(), false, 1).join());
    }

    @Test
    void rateLimitsExcessiveKnocks() {
        HostPermissions perms = new HostPermissions();
        perms.setMaxKnocksPerMinute(3);
        HostGate gate = new HostGate("Host", perms, new InviteManager(), n -> false, n -> false, n -> false);
        assertEquals(WRONG_ID, knock(gate, "Spammer", "bad1", false, 1).join());
        assertEquals(WRONG_ID, knock(gate, "Spammer", "bad2", false, 1).join());
        assertEquals(WRONG_ID, knock(gate, "Spammer", "bad3", false, 1).join());
        assertEquals(RATE_LIMITED, knock(gate, "Spammer", "bad4", false, 1).join());
    }

    @Test
    void reconnectPolicyBackoffWorks() {
        ReconnectPolicy policy = new ReconnectPolicy(1000, 5000, 3);
        assertTrue(policy.onDisconnected(0));
        assertEquals(1000, policy.remainingDelayMs(0));
        assertTrue(policy.onDisconnected(1000));
        assertEquals(2000, policy.remainingDelayMs(1000));
        assertTrue(policy.onDisconnected(3000));
        assertEquals(4000, policy.remainingDelayMs(3000));
        assertFalse(policy.onDisconnected(7000));
        assertEquals(ReconnectPolicy.State.FAILED, policy.state());

        policy.triggerImmediate(8000);
        assertTrue(policy.shouldAttemptNow(8000));
        policy.onConnected();
        assertEquals(ReconnectPolicy.State.CONNECTED, policy.state());
        assertEquals(0, policy.attempts());
    }
}
