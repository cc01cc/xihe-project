# xihe-control-plane

Xihe Control Plane — a Spring Boot management service responsible for configuration management,
user authentication, and Agent orchestration.

## Tech stack

- **Java 25** + **Spring Boot 4.2.0**
- **PostgreSQL** — data storage
- **Maven** — build tool

## Development

```bash
./mvnw spring-boot:run    # start the dev server in the default JVM mode
./mvnw test               # run tests
```

The repository task `mise run dev:cp` also starts a local control plane.

## Experimental Native Image (Windows x64)

The native build is opt-in and experimental, not a supported release artifact. The default
`dev:cp` and `spring-boot:run` paths stay on the regular JVM.

The verified toolchain targets Windows x64 only: GraalVM Community Edition 25.4.4.1.1
(JDK 25.0.4.1.1), installed portably and configured per process.

The AOT step starts the CP application context, so use a run-specific throwaway PostgreSQL
database and Runtime channel; never use the daily development database. Building also requires
Visual Studio C/C++ build tools and the Windows SDK.

### Build

In a PowerShell process scoped to the portable GraalVM JDK, set `JAVA_HOME` and prepend its `bin`
directory to `PATH`:

```powershell
$env:JAVA_HOME = '<portable GraalVM root>'
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
$env:XIHE_CP_DATASOURCE_URL = 'jdbc:postgresql://127.0.0.1:<port>/<throwaway-database>'
$env:XIHE_CP_DATASOURCE_USERNAME = 'xihe'
$env:XIHE_CP_DATASOURCE_PASSWORD = '<ephemeral password>'
$env:XIHE_CHANNEL_ENABLED = 'true'
$env:XIHE_LOAD_DOTENV = '0'
mvn -Pnative,native-build,native-aot -DskipTests prepare-package native:compile-no-fork
```

`process-aot` is bound to `prepare-package`, while Native Build Tools' `native:compile` forks the
package lifecycle. Run `prepare-package` followed by the no-fork goal in the same Maven session so
the AOT profile configuration survives.

The Windows output is `target/control-plane.exe`.

### Profile semantics

- `native-aot` activates the Spring profile of the same name. `application-native-aot.properties`
  disables `.env` loading and only permits the explicit `XIHE_CP_DATASOURCE_URL` or the run-scoped
  PG port.
- The profile-only `NativeAotDataSourceConfiguration` creates a primary Hikari DataSource from the
  explicit URL. Without the URL it uses only the isolated bootstrap database `xihe` on that run's
  port, and it fails when both are absent, so there is no embedded H2 or daily-port fallback.
- The same profile enables `spring.aot.jpa.repositories.use-entitymanager=true` so Spring Data JPA
  uses the real `EntityManagerFactory`.
- Database passwords stay in the process environment. The native host runner activates the same
  Spring profile; ordinary JVM and H2 test configuration is unchanged.

### Selected Native Test probe

With the portable GraalVM JDK active, run the bounded component probe from
`packages/control-plane`:

```powershell
mvn -PnativeTest,native-build,native-test-probe -Dtest=NativeImageCompatibilityProbeTest test
```

The `native` and `nativeTest` profile ids come from the Spring Boot parent POM (native compilation
and the native test image respectively); this repository declares `native-build`, `native-test-probe`
and `native-aot`.

The `native-test-probe` profile compiles only this class and shares its output directory with
Spring Test AOT and Native Build Tools.

The probe covers JWT access-token round-trip, `AuthResponse` access-token JSON serialization,
ConfigDomainSchema discovery and validation, and PDFBox splitting plus FileProxy output. Four
tests pass in the Windows native test image. The component probe does not replace the
`native-compat` host lane.

### Runtime limitations

- Tomcat platform MBean metrics are unsupported in the tested GraalVM native executable, so
  `native-aot` excludes `TomcatMetricsAutoConfiguration`; JVM metrics configuration is unchanged.
- `/ready` requires authentication; anonymous access returns 401.
- Linux and macOS are unverified.

## Verified platform matrix

| Surface | Verified status |
| --- | --- |
| OS and architecture | Windows 11 Pro x64, the only locally tested builder platform; Linux and macOS unverified |
| GraalVM | Community Edition 25.4.4.1.1 / JDK 25.0.4.1.1, portable and process-scoped |
| Native compiler prerequisites | Visual Studio 18 Community, MSVC 14.51.36231, Windows SDK 10.0.26100.0 |
| Native test probe | Four tests pass: JWT round-trip, AuthResponse JSON, ConfigDomainSchema, PDFBox |
| Full CP host lane | Passed on an isolated stack with `--jar-mode=native --batch=native-compat`: 2 passed / 1 skipped / 0 failed |
| Host lane coverage | Provider connections, CP to Agent chat, `write_file` approval, SSE terminal events, message read-back, checkpoint capture, Runtime MCP, channel handshake |
| Native metadata source | Tracing-agent capture on the JVM host lane; only `INVOKE_PUBLIC_METHODS` and `INVOKE_PUBLIC_CONSTRUCTORS`, no package-wide reflection |
| Native-only limitation | Tomcat platform-MBean metrics disabled in `native-aot`; `/ready` needs authentication; Linux and macOS unverified |
| Build envelope | 8 GiB builder heap, one worker, 512 MiB Maven heap, 2700-second deadline, at least 20 GiB free on the build drive |

The host lane teardown reverse check found 0 containers, 0 volumes, 0 networks and 0 Sandboxes.
The request-side record hints are defensive and may be trimmed once a host run proves them
redundant. This matrix describes measured local compatibility, not a release-support commitment.
