# Releasing

This file describes how a release of oie-derby-to-postgres is made. Diridium signs its releases
with a hardware key that isn't part of this repository; a fork signs with its own key, or not at
all. `vX.Y.Z` below is the version being released.

## 1. Build and test

```
./scripts/install-engine-jars.sh
mvn -B -ntp clean verify
```

The tests need a PostgreSQL server with the `OIE_TEST_POSTGRES_*` variables set (README, Building).
Don't release a build made with `-DskipTests`. The build writes `target/oie-derby-to-postgres.jar`.

## 2. Set the version

The version is `<version>` in `pom.xml`, and only there. `--help` prints it.

To build from another engine release's scripts and classes, set `mc.version`, and set
`oie.dist.sha256` from that release's `sha256sums` file. Then start each supported release, and
the new one, on an empty PostgreSQL database and compare `pg_dump --schema-only` of the results;
the tables must match.

Add a new release to `Refusals.SUPPORTED_VERSIONS` and `e2e/engines.txt`. A test fails until the
two list the same releases, and CI runs the end-to-end check for each release in
`e2e/engines.txt`. `--help` and the tool's messages take the list from `SUPPORTED_VERSIONS`. Then
update the other text that names the releases: the docs, the description in `pom.xml`, comments and
`src/main/resources/META-INF/THIRD-PARTY-NOTICES.txt`. `git grep -n -E '4\.(5\.2|6\.0|7\.0)'` finds
them; the tests that check the list fail until they are updated.

## 3. Tag

Merge to `main`, wait for its Build run to pass, then tag that commit:

```
git tag vX.Y.Z
git push origin vX.Y.Z
```

The release workflow waits for the commit's Build run, checks the tag against `pom.xml`, runs the
tests again, and stages a draft release with `oie-derby-to-postgres.jar` and
`oie-derby-to-postgres.jar.sha256`. It refuses a tag whose release is already published; if a draft
exists, it replaces the draft's files.

## 4. Sign

The `signing` profile signs the jar with `jarsigner` during `package`. It reads two files from the
repository root, which git ignores: `yubikey-pkcs11.cfg`, the PKCS#11 configuration for the key's
driver, and `certchain.pem`, the signing certificate's chain. For another key, write those two
files for it, or change the `signing.*` properties in `pom.xml`.

On the tagged commit, with the `OIE_TEST_POSTGRES_*` variables set as in step 1:

```
read -rs PIN
mvn -B -ntp clean verify -Psigning -Dsigning.storepass="$PIN"
unset PIN
jarsigner -verify -strict target/oie-derby-to-postgres.jar
```

`read -s` takes the PIN without echoing it or leaving it in your shell history. During the build
the PIN is on Maven's command line, which any process on the machine can read. Maven copies that
command line into the environment variable `MAVEN_CMD_LINE_ARGS`, which the processes the build
starts inherit, the tests among them, and maven-jarsigner-plugin passes the PIN to `jarsigner` as an
argument. Diridium accepts this exposure because the PIN works only with the YubiKey, a physical key
that is attached for the signing build alone. While that build runs, code in it could use the PIN
and the key.

`jarsigner` prints "jar verified." for a good signature. Download the draft's unsigned jar and
compare the two: their entries should be the same apart from the signature files and the manifest.
Check the release is still a draft; the first command below prints `true`. Then replace the draft's
jar and its `.sha256` file, which CI made for the unsigned jar:

```
gh release view vX.Y.Z --json isDraft -q .isDraft
cd target
sha256sum oie-derby-to-postgres.jar > oie-derby-to-postgres.jar.sha256
gh release upload vX.Y.Z oie-derby-to-postgres.jar oie-derby-to-postgres.jar.sha256 --clobber
```

## 5. Publish

Download the draft's jar, check it against its `.sha256` file, and run `java -jar
oie-derby-to-postgres.jar --help`. Write the notes: what changed, and the engine releases the tool
converts from. Then publish the draft by hand. If a published release's jar turns out wrong,
release a new version and leave the published files as they are.
