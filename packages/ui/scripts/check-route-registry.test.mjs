import assert from "node:assert/strict";
import { test } from "node:test";
import { checkEntryContracts, classify, collectEntries, REASON } from "./check-route-registry.mjs";

const barePath = (path) => path.split(/[?#]/, 1)[0];

const named = (path, name) => ({
    name,
    path: barePath(path),
    matched: [{ path: barePath(path), name, redirect: undefined }],
});

const redirected = (path) => ({
    name: undefined,
    path: barePath(path),
    matched: [{ path: barePath(path), meta: { entryFromHome: true }, redirect: () => path }],
});

const defaultModule = {
    id: "resources",
    path: "/resources",
    basePath: "/resources",
    entryFromHome: {
        root: "/resources",
        targets: ["/resources/credentials?layer=USER"],
    },
    items: [],
};

test("collectEntries includes the default-landing root and every candidate target", () => {
    assert.deepEqual(collectEntries([defaultModule]), [
        {
            module: "resources",
            kind: "module.path",
            path: "/resources",
            behavior: "default-landing",
        },
        {
            module: "resources",
            kind: "entryFromHome.targets[0]",
            path: "/resources/credentials?layer=USER",
            behavior: "direct",
        },
    ]);
});

test("default landing root must redirect and candidate targets must be named routes", () => {
    const entries = collectEntries([defaultModule]);
    const failures = classify(entries, (path) =>
        path === "/resources"
            ? redirected("/resources")
            : named("/resources/credentials?layer=USER", "resources-credentials"),
    );
    assert.equal(failures.length, 0);
});

test("wrong default target gets a stable default-target error code", () => {
    const entries = collectEntries([defaultModule]);
    const failures = classify(entries, (path) =>
        path === "/resources" ? redirected("/resources") : redirected("/elsewhere"),
    );
    assert.equal(failures.length, 1);
    assert.equal(failures[0].reason, REASON.DEFAULT_TARGET);
});

test("entry contract rejects root drift and targets outside the root namespace", () => {
    assert.equal(checkEntryContracts([defaultModule]).length, 0);
    assert.equal(
        checkEntryContracts([
            {
                ...defaultModule,
                entryFromHome: {
                    root: "/other",
                    targets: ["/elsewhere"],
                },
            },
        ]).length,
        2,
    );
});
