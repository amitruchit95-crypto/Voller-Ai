const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_123";
const BOB_UID = "bob_uid_456";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function pastDate(msAgo = 2000) {
  return new Date(Date.now() - msAgo);
}

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated user cannot read or write any collection", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("conversations").get()
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("library").get()
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("projects").get()
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("scheduled_tasks").get()
  );
});

test("UserProfile: owner create/update succeeds, shadow field & cross-user fail", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = pastDate(5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      displayName: "Alice",
      email: "alice@example.com",
      voiceId: "nova",
      speechRate: 1.0,
      language: "auto",
      themeMode: "system",
      reasoningMode: "balanced",
      autoScroll: true,
      saveHistory: true,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Partial settings update
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).update({
      voiceId: "orion",
      speechRate: 1.25,
      themeMode: "dark",
      updatedAt: pastDate(1000),
    })
  );

  // Cross-user read/write denied
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).update({
      displayName: "Hacked",
      updatedAt: pastDate(500),
    })
  );

  // Shadow field rejected
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      isAdmin: true,
      updatedAt: pastDate(500),
    })
  );

  // Future timestamp rejected
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      displayName: "Future",
      updatedAt: new Date(Date.now() + 60000),
    })
  );
});

test("Projects & Conversations & Messages: full lifecycle and relational integrity", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = pastDate(5000);

  // Create project
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("projects")
      .doc("proj_1")
      .set({
        name: "Physics Notes",
        description: "Quantum mechanics study",
        instructions: "Explain equations step by step.",
        createdAt: created,
        updatedAt: created,
      })
  );

  // Create conversation linked to existing project
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("conv_1")
      .set({
        title: "Schrodinger Equation",
        projectId: "proj_1",
        lastMessagePreview: "Explain wave functions",
        messageCount: 1,
        createdAt: created,
        updatedAt: created,
      })
  );

  // Creating conversation referencing non-existent project fails
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("conv_orphan")
      .set({
        title: "Orphan",
        projectId: "proj_missing",
        lastMessagePreview: "",
        messageCount: 0,
        createdAt: created,
        updatedAt: created,
      })
  );

  // Rename conversation
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("conv_1")
      .update({
        title: "Quantum Wave Functions",
        updatedAt: pastDate(1000),
      })
  );

  // Add messages
  const msgRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("conversations")
    .doc("conv_1")
    .collection("messages")
    .doc("msg_1");

  await assertSucceeds(
    msgRef.set({
      role: "user",
      content: "Explain the Schrodinger equation.",
      sequence: 1,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Edit user message content
  await assertSucceeds(
    msgRef.update({
      content: "Explain the time-dependent Schrodinger equation step by step.",
      updatedAt: pastDate(1000),
    })
  );

  // Cannot mutate message role or createdAt
  await assertFails(
    msgRef.update({
      role: "model",
      updatedAt: pastDate(500),
    })
  );

  // List queries match Kotlin repository
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("projects").get()
  );
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("conversations").get()
  );
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("conv_1")
      .collection("messages")
      .get()
  );

  // Cross-user access denied
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("conversations").get()
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("conv_1")
      .collection("messages")
      .get()
  );
});

test("Library & ScheduledTasks: create, update, delete, and strict bounds", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = pastDate(5000);

  // Create library item (PDF document)
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("library")
      .doc("doc_1")
      .set({
        fileName: "calculus_worksheet.pdf",
        mimeType: "application/pdf",
        category: "document",
        sizeBytes: 102400,
        extractedSummary: "Integration problems chapter 5",
        localVaultKey: "vault_doc_1.enc",
        createdAt: created,
        updatedAt: created,
      })
  );

  // Reject invalid category
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("library")
      .doc("doc_bad")
      .set({
        fileName: "bad.exe",
        mimeType: "application/octet-stream",
        category: "executable",
        sizeBytes: 100,
        extractedSummary: "",
        createdAt: created,
        updatedAt: created,
      })
  );

  // Create scheduled task
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("scheduled_tasks")
      .doc("task_1")
      .set({
        title: "Daily Study Quiz",
        prompt: "Give me 3 calculus practice questions with solutions.",
        scheduleLabel: "Every day at 8:00 AM",
        cadence: "daily",
        nextRunAtMillis: Date.now() + 86400000,
        enabled: true,
        createdAt: created,
        updatedAt: created,
      })
  );

  // Toggle enabled
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("scheduled_tasks")
      .doc("task_1")
      .update({
        enabled: false,
        updatedAt: pastDate(1000),
      })
  );

  // Cross-user delete denied
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("scheduled_tasks")
      .doc("task_1")
      .delete()
  );

  // Owner delete succeeds
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("scheduled_tasks")
      .doc("task_1")
      .delete()
  );
});
