package dev.agentpay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import dev.agentpay.core.EventLog;
import dev.agentpay.core.Keys;
import dev.agentpay.core.Mandate;
import dev.agentpay.core.Passkey;
import dev.agentpay.core.Policy;
import dev.agentpay.core.Purchase;
import dev.agentpay.core.Purchase.Status;
import dev.agentpay.core.PurchaseService;
import dev.agentpay.gateway.PaymentGateway;
import dev.agentpay.gateway.PaymentSwitch;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PasskeyTest {
    private static final String ORIGIN = "http://localhost:8080";
    private static final int TOUCHED = 0x01;
    private static final int VERIFIED = 0x05;
    private static final byte[] ID = {1, 2, 3, 4};

    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private final TestClock clock = new TestClock();
    private final TestShop shop = new TestShop(clock);
    private final KeyPair userKey = Keys.generate();
    private final KeyPair device = Keys.generate();
    private EventLog log;
    private PurchaseService service;

    @Before
    public void start() throws Exception {
        log = new EventLog(folder.getRoot().toPath().resolve("audit.log"));
        PaymentGateway gateway = new PaymentGateway() {
            @Override
            public String name() {
                return "test";
            }

            @Override
            public Result charge(Charge charge) {
                return new Paid("ref");
            }
        };
        service = new PurchaseService(List.of(shop), Policy.DEFAULT, new PaymentSwitch(
                List.of(new PaymentSwitch.Route(gateway, 100_00, 500_00, Set.of("eur"))), clock), log, userKey, clock);
    }

    @After
    public void stop() throws Exception {
        log.close();
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static byte[] clientData(String type, byte[] challenge, String origin) {
        return ("{\"type\":\"" + type + "\",\"challenge\":\"" + Passkey.encode(challenge) + "\",\"origin\":\"" + origin + "\"}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] authenticatorData(String site, int flags) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(sha256(site.getBytes(StandardCharsets.UTF_8)));
        out.write(flags);
        out.writeBytes(new byte[4]);
        if ((flags & 0x40) != 0) {
            out.writeBytes(new byte[17]);
            out.write(ID.length);
            out.writeBytes(ID);
        }
        return out.toByteArray();
    }

    private static Passkey register(KeyPair key, int flags) throws Exception {
        byte[] challenge = {9};
        return Passkey.register(Passkey.encode(ID), Passkey.encode(key.getPublic().getEncoded()),
                Passkey.encode(authenticatorData("localhost", flags)),
                Passkey.encode(clientData("webauthn.create", challenge, ORIGIN)), challenge, ORIGIN);
    }

    private static Passkey.Proof sign(KeyPair key, byte[] challenge, String type, String origin, String site, int flags)
            throws Exception {
        byte[] data = authenticatorData(site, flags);
        byte[] client = clientData(type, challenge, origin);
        Signature signer = Signature.getInstance(key.getPrivate().getAlgorithm().equals("RSA") ? "SHA256withRSA" : "SHA256withECDSA");
        signer.initSign(key.getPrivate());
        signer.update(data);
        signer.update(sha256(client));
        return new Passkey.Proof(Passkey.encode(data), Passkey.encode(client), Passkey.encode(signer.sign()));
    }

    private static Passkey.Proof sign(KeyPair key, byte[] challenge) throws Exception {
        return sign(key, challenge, "webauthn.get", ORIGIN, "localhost", VERIFIED);
    }

    private Mandate propose() throws Exception {
        shop.price = 40_00;
        return service.draftMandate(service.propose("agent", shop.id(), "g1", 30_00, 24, "").purchase().id());
    }

    @Test
    public void acceptsEllipticAndRsaPasskeys() throws Exception {
        KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(2048);
        for (KeyPair key : List.of(device, rsa.generateKeyPair())) {
            register(key, 0x45).verify(sign(key, new byte[] {7}), new byte[] {7});
        }
    }

    @Test
    public void refusesWeakOrIncompleteRegistrations() throws Exception {
        assertThrows(Passkey.InvalidPasskeyException.class, () -> register(device, 0x41));
        assertThrows(Passkey.InvalidPasskeyException.class, () -> register(device, 0x05));
        KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(1024);
        KeyPair weak = rsa.generateKeyPair();
        assertThrows(Passkey.InvalidPasskeyException.class, () -> register(weak, 0x45));
    }

    @Test
    public void refusesEveryAlteredSignature() throws Exception {
        Passkey passkey = register(device, 0x45);
        byte[] challenge = {7};
        Passkey.Proof good = sign(device, challenge);
        List<Passkey.Proof> bad = List.of(
                sign(device, new byte[] {8}),
                sign(Keys.generate(), challenge),
                sign(device, challenge, "webauthn.create", ORIGIN, "localhost", VERIFIED),
                sign(device, challenge, "webauthn.get", "http://localhost:8081", "localhost", VERIFIED),
                sign(device, challenge, "webauthn.get", ORIGIN, "evil.example", VERIFIED),
                sign(device, challenge, "webauthn.get", ORIGIN, "localhost", TOUCHED),
                new Passkey.Proof(good.authenticatorData(), good.clientData(), Passkey.encode(new byte[] {0x30, 6, 2, 1, 0, 2, 1, 0})),
                new Passkey.Proof("", good.clientData(), good.signature()),
                new Passkey.Proof(good.authenticatorData(), "e30", good.signature()));
        for (Passkey.Proof proof : bad) {
            assertThrows(Passkey.InvalidPasskeyException.class, () -> passkey.verify(proof, challenge));
        }
        passkey.verify(good, challenge);
    }

    @Test
    public void onlyThePasskeyApprovesOnceItExists() throws Exception {
        service.addPasskey(register(device, 0x45));
        Mandate mandate = propose();
        assertThrows(PurchaseService.ConflictException.class, () -> service.approve(mandate.purchaseId()));
        Purchase p = service.approve(mandate, sign(device, Passkey.challenge(mandate.statement())));
        assertEquals(Status.WAITING, p.status());
        assertThrows(PurchaseService.ConflictException.class, () -> service.addPasskey(register(device, 0x45)));
    }

    @Test
    public void changingAnyTermBreaksTheSignature() throws Exception {
        service.addPasskey(register(device, 0x45));
        Mandate m = propose();
        Passkey.Proof proof = sign(device, Passkey.challenge(m.statement()));
        for (Mandate changed : List.of(
                new Mandate(m.id(), m.purchaseId(), m.merchantId(), m.sku(), m.title(), 90_00, m.currency(), m.expiresAt()),
                new Mandate(m.id(), m.purchaseId(), "other", m.sku(), m.title(), m.maxAmount(), m.currency(), m.expiresAt()),
                new Mandate(m.id(), m.purchaseId(), m.merchantId(), "g2", m.title(), m.maxAmount(), m.currency(), m.expiresAt()),
                new Mandate(m.id(), m.purchaseId(), m.merchantId(), m.sku(), m.title(), m.maxAmount(), m.currency(),
                        m.expiresAt().plusSeconds(1)))) {
            assertThrows(PurchaseService.ConflictException.class, () -> service.approve(changed, proof));
        }
        assertEquals(Status.PENDING_APPROVAL, service.find(m.purchaseId()).orElseThrow().status());
    }

    @Test
    public void signatureIsCheckedAgainWhenThePriceDropsAfterARestart() throws Exception {
        service.addPasskey(register(device, 0x45));
        Mandate m = propose();
        service.approve(m, sign(device, Passkey.challenge(m.statement())));
        log.close();
        start();
        shop.price = 25_00;
        clock.advance(Duration.ofMinutes(1));
        service.checkWaiting();
        Purchase p = service.find(m.purchaseId()).orElseThrow();
        assertEquals(Status.PAID, p.status());
        assertTrue(p.checks().stream().anyMatch(c -> c.rule().equals("human-signature") && c.passed()));
    }

    @Test
    public void removingThePasskeyRevokesWhatItApproved() throws Exception {
        service.addPasskey(register(device, 0x45));
        Mandate m = propose();
        service.approve(m, sign(device, Passkey.challenge(m.statement())));
        service.removePasskey();
        shop.price = 25_00;
        service.checkWaiting();
        Purchase p = service.find(m.purchaseId()).orElseThrow();
        assertEquals(Status.DECLINED, p.status());
        assertEquals("63", p.code());
        assertFalse(service.passkey().isPresent());
    }
}
