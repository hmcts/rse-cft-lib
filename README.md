# RSE CFT lib ![Build](https://github.com/hmcts/rse-cft-lib/actions/workflows/build.yml/badge.svg) ![GitHub tag (latest SemVer)](https://img.shields.io/github/v/tag/hmcts/rse-cft-lib?label=release)

## A reform common component SDK

### Rationale

Improved local development and robust automated tests when working with CCD:

* Bring CCD & other common components into your project as library dependencies
  * Ensure consistent cross-team development environments
  * Manage breaking common component changes
* Rapid & reliable creation of isolated CCD environments
* Reduced RAM requirements & improved performance
  * Run Java common components in the same JVM as your application
* Improved debugging
  * Set breakpoints & step through the source of included CFT services
* A [Java API](lib/bootstrapper/src/main/java/uk/gov/hmcts/rse/ccd/lib/api/CFTLib.java) for:
  * Definition imports
  * Role creation
* Includes a test runner for automated integration tests
* Simple setup
* Fast reload your application with [spring boot devtools](https://docs.spring.io/spring-boot/docs/current/reference/html/using.html#using.devtools) for productive development
* Inbuilt AAT secret management ([az cli](https://docs.microsoft.com/en-us/cli/azure/install-azure-cli) required)


## Prerequisites

- Java 21
- Gradle 8.7
- Docker (not needed in [process mode](#running-without-docker))
- [Azure CLI](https://docs.microsoft.com/en-us/cli/azure/install-azure-cli) (when using automated AAT secret management)

The bundled Docker Compose environment pulls some HMCTS images from `hmctsprod.azurecr.io`. Log in before running `bootWithCCD` or `cftlibTest`:

```sh
az login
az acr login --name hmctsprod
```

### Running CFTLib in GitHub Actions

GitHub Actions workflows that run `bootWithCCD`, `cftlibTest`, or any other task that starts the bundled Docker Compose environment need Docker access to `hmctsprod.azurecr.io`.

First, the repository must be allowed to exchange GitHub's OIDC token for an Azure token. Add the repository subjects to [`hmcts/azure-github-federation-config`](https://github.com/hmcts/azure-github-federation-config), under an app registration with `AcrPull` on the `hmctsprod` ACR resource group.

```yaml
- name: DTS Developers GitHub Actions ACR Puller 1
  subjects:
    - 'repo:hmcts/<repo-name>:ref:refs/heads/main'
    - 'repo:hmcts/<repo-name>:pull_request'
  permissions:
    - role_definition_name: 'AcrPull'
      scopes:
        - /subscriptions/8999dec3-0104-4a27-94ee-6588559729d1/resourceGroups/rpe-acr-prod-rg
```

Then log in to Azure and ACR before running the CFTLib task:

```yaml
permissions:
  contents: read
  id-token: write

steps:
  - uses: actions/checkout@v4

  - name: Az CLI login
    uses: azure/login@532459ea530d8321f2fb9bb10d1e0bcf23869a43
    with:
      client-id: 7dbe3da2-315b-4937-bac6-3ab22a9c7b91
      tenant-id: 531ff96d-0ae9-462a-8d2d-bec7c0b42082
      allow-no-subscriptions: true

  - name: ACR Login
    run: az acr login --name hmctsprod

  - name: Run CFTLib tests
    run: ./gradlew cftlibTest
```

Use the `client-id` for the app registration that contains your repository's federated credential. The example above is the shared app registration used by this repository; other repositories should use whichever app registration contains their own `repo:hmcts/<repo-name>:...` subjects.

## Example integrations

- [No fault divorce](https://github.com/hmcts/nfdiv-case-api)
- [Adoption](https://github.com/hmcts/adoption-cos-api)

## Getting started

### Add HMCTS Azure Artifacts as a Gradle plugin repository

The plugin is hosted on [Azure Artifacts](https://hmcts.github.io/cloud-native-platform/common-pipeline/publishing-libraries/java.html) so you must add the following to your project's `settings.gradle`;

```gradle
pluginManagement {
    repositories {
        gradlePluginPortal()
        maven {
            url 'https://pkgs.dev.azure.com/hmcts/Artifacts/_packaging/hmcts-lib/maven/v1'
        }
    }
}
```

### 1. Integrate the Gradle plugin in your build script

```gradle
plugins {
  id 'com.github.hmcts.rse-cft-lib' version '[@top of page]'
}
```

This will define the following in your Gradle build:

- A ```bootwithCCD``` task which launches
  - (in one JVM)
    - Your spring boot application
    - CCD Data store
    - CCD Definition store
    - CCD User profile
    - CCD Case document Access Management (CDAM)
    - Access Management role assignment service
    - Assign access to a case
    - Doc Assembly
    - WA Task Management API
  - (in docker)
    - Required dependencies (postgres, elasticsearch etc)
    - XUI Manage cases
    - XUI Manage org
- A `cftlibTest` task
  - Run automated CCD integration tests  
- Sourcesets
  - `cftlib`
    - For code that should run when running with CCD 
  - `cftlibTest`
    - For integration tests
- Dependency configurations
  - `cftlibImplementation`
    - For dependencies you need when running with CCD
  - `cftlibTestImplementation`
    - For integration test dependencies

### 2. Define your CFTLib configuration

A Java API is provided for interacting with CFT services to perform common tasks such as creating roles and importing CCD definitions.

This API is accessed by providing an implementation of the [CFTLibConfigurer](https://github.com/hmcts/rse-cft-lib/blob/main/lib/rse-cft-lib/src/main/java/uk/gov/hmcts/rse/ccd/lib/api/CFTLib.java) interface in the cftlib sourceset, which will be invoked by the library during startup once all CFT services are ready.

```java
@Component
public class CFTLibConfig implements CFTLibConfigurer {

  @Override
  public void configure(CFTLib lib) {
    // Create a CCD user profile
    lib.createProfile("banderous","DIVORCE", "NO_FAULT_DIVORCE", "Submitted");
    // Create roles
    lib.createRoles(
        "caseworker-divorce",
        ...
    );
    // Configure the AM role assignment service
    var json = Resources.toString(Resources.getResource("cftlib-am-role-assignments.json"), StandardCharsets.UTF_8);
    lib.configureRoleAssignments(json);
    
    // Import a CCD definition xlsx
    var def = getClass().getClassLoader().getResourceAsStream("NFD-dev.xlsx").readAllBytes();
    lib.importDefinition(def);
  }
}
```

Note that your CFTLibConfigurer implementation must be in the cftlib sourceset.

#### Configuring cftlib before it starts

A `CFTLibConfigurer` runs once cftlib is up. By then the containers cftlib starts have read what
they only read as they start: ExUI its environment, and the Service Bus emulator its topics and
subscriptions. A `CFTLibBootConfigurer` in the cftlib sourceset configures these before anything
starts:

```java
public class CivilCftlibBoot implements CFTLibBootConfigurer {

  @Override
  public void configure(CFTLibBoot boot) {
    // ExUI's hearings tab calls this service, on port 4000, for CIVIL cases, and the Service Bus
    // emulator gets hmc-to-civil-subscription, receiving HMC's updates for AAA6 and AAA7.
    boot.addHearingsService(HearingsService.of("CIVIL", 4000, "AAA6", "AAA7"));
  }
}
```

cftlib finds it with `ServiceLoader` on the application's and its tests' classpaths, so list it in
`src/cftlib/resources/META-INF/services/uk.gov.hmcts.rse.ccd.lib.api.CFTLibBootConfigurer`:

```
uk.gov.hmcts.reform.civil.cftlib.CivilCftlibBoot
```

It runs before Spring starts, so it needs a public no-argument constructor and can't be injected
with anything. A hearings service is ignored, with a warning, if the task hasn't turned on `hmc`.
See [Hearings](#hearings-and-the-hmi-stand-in).

#### Test users

`createIdamUser` creates an account in the IDAM simulator, whose password is `password`. Give an account a name and a
label to have the login page list it, grouped by label, so people can sign in without looking up test users' emails:

```java
lib.createIdamUser(IdamUser.quickLogin("Judges", "Amy", "Powell", "DJ.Amy.Powell@ejudiciary.net",
    "caseworker", "caseworker-civil", "caseworker-civil-judge"));
```

To give the user role assignments, name it by the id `createIdamUser` returns. The simulator derives each user's id
from their email (`UUID.nameUUIDFromBytes(email.getBytes())`), so a JSON file of role assignments can give the id
directly.

Role assignments are loaded on every boot, into a database that keeps the case roles users gain while using the stack.
Mark an entry `"replaceOrganisationRoles": true` to replace the user's organisational roles, as organisational role
mapping does, rather than adding them again (`"overrideAll": true` replaces every assignment the user has). The flag
only removes organisational roles, so any case roles listed in the entry are still added again on every boot: use it
on entries that list organisational roles alone.

CCD definitions can also be imported directly from the JSON source used by the CCD definition processor:

```java
lib.importJsonDefinition(
    new File("ccd-definitions/jurisdictions/england-wales/json")
);
```

This supports split sheet directories, the processor's `AccessControl` and `UserRoles` shorthand, and
process environment or system property substitutions beginning with `CCD_DEF`.

Consumers that need a template, additional substitutions, or filename exclusions should configure them
explicitly:

```java
lib.importJsonDefinition(
    new File("ccd-definitions/json"),
    new File("ccd-definitions/data/ccd-template.xlsx"),
    Map.of(
        "CALLBACK_URL", "http://localhost:8080",
        "DATA_STORE_URL", "http://localhost:4452"
    ),
    "*-prod.json"
);
```

The template supplies sheet names, columns, and defaults in the same way as the JSON-to-XLSX processor.
CFTLib does not discover environment configuration, templates, or exclusions for the explicit API; these
remain under the consuming project's control. Imports fail when an uppercase configuration placeholder such
as `${CALLBACK_URL}` remains unresolved; CCD runtime expressions such as `${caseReference}` are preserved.

### 3. Launch your application + CCD
```gradle
./gradlew bootWithCCD
```

This will launch (in a single JVM):

* Your application
* CCD data, definition & user profile services
* AM role assignment service
* Assign access to a case
* Doc assembly
* WA Task Management API

Plus (in docker):

* CCD & AM dependencies (postgres & elastic search)
* XUI manage cases, available on http://localhost:3000
* XUI manage org, available on http://localhost:3001

The manage cases port can be overridden using the environment variable `XUI_PORT` and manage orgs can be overridden with `XUI_MO_PORT`.
To pass arbitrary environment variables into the XUI manage cases container, prefix them with `RSE_LIB_XUI_ENV_`.
For example, set `RSE_LIB_XUI_ENV_DECENTRALISED_EVENT_BASE_URLS='{"E2E":"https://example.com"}'`.

Document upload throttling is off by default, so that test suites can upload in quick succession.
To turn it back on, set `RSE_LIB_XUI_ENV_DOCUMENT_UPLOAD_THROTTLE_INITIAL_MS` and `RSE_LIB_XUI_ENV_DOCUMENT_UPLOAD_THROTTLE_MAX_MS`.

ElasticSearch indexing is handled by a simple poller [functionally equivalent to logstash](cftlib/lib/runtime/src/main/java/uk/gov/hmcts/rse/ccd/lib/ESIndexer.java)

### 4. Debugging

Your application may be debugged simultaneously with all bundled cft services, allowing you to browse the sourcecode of - and set breakpoints in - bundled cft services (the cftlib bundles java sources for all cft services).

#### From Intellij

Right click the bootWithCCD/cftlibTest Gradle task and select 'Debug...'

#### From command line

Launch with `--debug-jvm` and attach the debugger from your IDE.

```sh
./gradlew bootWithCCD --debug-jvm
```

### 5. Writing integration tests

A `CftlibTest` junit base class is provided for writing robust automated integration tests that test your application end-to-end with CCD.

```java
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestWithCCD extends CftlibTest {
    @Test
    public void bootsWithCCD() {
    }
}
```

Tests must be placed in the `cftlibTest` sourceset.

Run a single class using a simple or fully qualified class name:

```bash
./gradlew cftlibTest --tests MyTest
./gradlew cftlibTest --tests uk.gov.hmcts.example.MyTest
```

Quote `*` wildcards to prevent shell expansion. Repeat `--tests` to include several class patterns:

```bash
./gradlew cftlibTest --tests '*CaseTest' --tests 'uk.gov.hmcts.example.OtherTest'
```

Filters select classes within `uk.gov.hmcts`, not individual methods. Filtered runs fail if no tests match.
Without `--tests`, the existing package selection is unchanged. The task remains `CftlibExec` and uses
JUnit's ConsoleLauncher, so existing task selectors, configuration and `manifestTest` hooks still apply.

### 6. Configuration

#### Configuring the Cftlib tasks

`bootWithCCD` and `cftlibTest` can be configured individually or common configuration can be applied to the `CftlibExec` task type:

```groovy
tasks.withType(uk.gov.hmcts.rse.CftlibExec) {
    // Configure all Cftlib tasks
    environment ...
}
```

#### IDAM & S2S

Use either AAT's IDAM & S2S or local simulators, configurable via the ```authMode``` gradle task property. Setting `RSE_LIB_AUTH_MODE` to `local` or `aat` in the environment overrides it for the run, so a deployment can choose without editing the build script.

##### Local

```groovy
bootWithCCD {
    // IDAM simulator will be started on port 5062,
    // S2S simulator on port 8489
    authMode = uk.gov.hmcts.rse.AuthMode.Local
}
```

XUI redirects the browser to the IDAM simulator at `http://localhost:5062` for login. When the browser is not on the same
machine as cftlib, set `IDAM_SIMULATOR_BASE_URL_OUTSIDE_NETWORK` (or `XUI_IDAM_LOGIN_URL` to override XUI alone) to a URL
the browser can reach.

`bootWithCCD` keeps the simulator's users in `build/cftlib/idam-simulator/users.db`, so tokens issued before a restart stay valid after it. Users you remove from your configuration stay until you run `./gradlew clean` or delete that directory; `cftlibTest` and `dumpCCDDefinitions` keep their users in memory.

##### AAT (VPN required)

```groovy
bootWithCCD {
    // No idam or s2s simulators will be started and services will be configured to point to AAT idam & s2s.
    authMode = uk.gov.hmcts.rse.AuthMode.AAT
}
```

Secrets for AAT dependencies are automatically pulled and configured (from a cftlib Azure keyvault into build/cftlib/.aat-env).

The services check inbound service tokens with AAT's S2S, so an expired AAT token is refused as it is in AAT. The
exception is tokens signed with cftlib's own keys, which are in this repository: Camunda's from cftlib's lease, and
`generateDummyS2SToken`'s. These are accepted without that check unless they carry an expiry that has passed. With
local auth cftlib accepts any well-formed token, whatever its expiry or signature.

##### Overriding default S2S & IDAM ports

The default S2S port can be overridden by setting the `RSE_LIB_S2S_PORT` environment variable.


#### XUI LaunchDarkly client ID

XUI requires a valid LD client ID to function, which should be provided by setting the `XUI_LD_ID` environment variable.

#### Databases

##### Creating additional databases

If your application requires a database(s) then you can have the cftlib create them for you by setting the `RSE_LIB_ADDITIONAL_DATABASES` environment variable as a comma delimited value.

```
bootWithCCD {
    environment 'RSE_LIB_ADDITIONAL_DATABASES', 'my_db_1,my_db_2'
}
```

##### Accessing databases

Postgres is started on port 6432 (default) and can be accessed with user `postgres` password `postgres`

The default postgres port can be overridden by setting the `RSE_LIB_DB_PORT` environment variable.

Database connections can be obtained programmatically via the `Cftlib::getConnection` method on the CftlibApi.

##### Database names

| Service | Database name |
| ------- | ---- |
| CCD definition store | definitionstore |
| CCD data store | datastore |
| CCD user profile | userprofile |
| AM role assignment service | am |
| WA Task Management API | cft_task_db |

eg. to connect to ccd data store db 
```
psql postgresql://postgres:postgres@localhost:6432/datastore
```

#### Ports

Services run on the following default ports:

| Service | Port |
| ------- |------|
| CCD definition store | 4451 |
| CCD data store | 4452 |
| CCD user profile | 4453 |
| CCD case document Access Management | 4455 |
| AM role assignment service | 4096 |
| AAC assign access to a case | 4454 |
| Doc assembly | 8080 |
| WA Task Management API | 8087 |
| XUI Manage cases | 3000 |
| XUI Manage org | 3001 |
| IDAM Simulator* | 5062 |
| S2S Simulator* | 8489 |
| Payment service and GOV.UK Pay stand-ins\*\* | 8489 (the S2S simulator's) |

\* When running AuthMode.Local

\*\* With the `payments` feature, on the S2S simulator's port under `/payments` and `/payment-web`

### Clean boot

For a clean boot define the RSE_LIB_CLEAN_BOOT environment variable, which will force recreate all docker containers upon boot. In process mode it instead recreates the postgres data directory and rebuilds XUI. Either way it clears the IDAM simulator users that `bootWithCCD` keeps.

## Running without docker

Cftlib can run its dependencies on the host instead of in containers:

```groovy
tasks.withType(uk.gov.hmcts.rse.CftlibExec) {
    dependencyMode = uk.gov.hmcts.rse.DependencyMode.Process
}
```

Or per run, without touching the build script:

```sh
RSE_LIB_DEPENDENCY_MODE=process ./gradlew cftlibTest
```

| Dependency | In docker mode | In process mode |
| ---------- | -------------- | --------------- |
| Postgres | `postgres:16` container | postgres run from the binaries published by `io.zonky.test`, downloaded on first use and cached in `~/.cftlib` |
| Elasticsearch | `elasticsearch` container | a stub on port 9200 answering CCD's searches from postgres |
| IDAM simulator | — | in the cftlib JVM in both modes |
| XUI manage cases | container on port 3000 | built from a shallow clone with the host's node |
| XUI manage organisations | container on port 3001 | off by default |

Within a mode each dependency can be chosen individually, which is also how you point cftlib at something you already run, or opt out of one entirely:

| Variable | In docker mode | In process mode | Default |
| -------- | -------------- | --------------- | ------- |
| `RSE_LIB_DEPENDENCY_MODE` | | | `docker` |
| `RSE_LIB_DB` | `docker` | `embedded`, `external` | follows the mode |
| `RSE_LIB_ES` | `docker` | `stub`, `external` | follows the mode |
| `RSE_LIB_XUI` | `docker`, `off` | `process`, `off` | follows the mode; `off` for a process mode `cftlibTest` |
| `RSE_LIB_XUI_MO` | `docker`, `off` | `process`, `off` | `docker` in docker mode, `off` in process mode |
| `RSE_LIB_SERVICEBUS` | `docker`, `external` | `external` | `docker`; process mode needs `external` for `servicebus` and `hmc` |

The two sets do not mix: compose brings up every container it manages whatever the individual variables say, so `RSE_LIB_ES=docker` in process mode is rejected rather than half applied. Switch `RSE_LIB_DEPENDENCY_MODE` to run a dependency as a container.

`external` means cftlib uses something already running (for the Service Bus emulator, see [Running the Service Bus emulator outside cftlib](#running-the-service-bus-emulator-outside-cftlib)): set `RSE_LIB_DB_HOST`, `RSE_LIB_DB_PORT`, `RSE_LIB_DB_USERNAME` and `RSE_LIB_DB_PASSWORD` for a database, or `SEARCH_ELASTIC_HOSTS` for elasticsearch.

### The elasticsearch stub

The stub reads the case tables directly rather than maintaining an index, so there is no indexing lag — a case is searchable as soon as it is saved — and both the cftlib and SDK indexers are switched off. It answers the case type indices and `global_search`, for centralised and decentralised services alike.

It supports the clauses CCD and XUI generate, and **rejects anything else with a 400 naming the clause** rather than returning no hits, so a query it cannot answer fails loudly instead of passing locally and failing in AAT. It does not score, and its text matching approximates elasticsearch's analysis, so it is not the place to validate a search feature — go back to docker mode, or point `SEARCH_ELASTIC_HOSTS` at a real cluster with `RSE_LIB_ES=external`, for that.

It applies the analysis CCD's own mappings describe: a `.keyword` sub-field is matched and sorted lowercased and ascii folded, as `lowercase_normalizer` leaves it; `reference` ignores the hyphens the UI groups its digits with; a date bound with no time of day covers the whole of that day; and `o'brien` and `john.smith` are one word each, as the standard tokenizer leaves them.

What it does not read is each case type's **field types**, which is where it still differs from a real cluster. It is more permissive in two ways: sorting on an analysed text field, and a `nested` query on a path that is not mapped as nested, both answer here and are errors against a real cluster. It also returns different hits in these cases:

| | Elasticsearch | The stub |
| --- | --- | --- |
| `Email`, `Postcode`, `YesOrNo` fields | whole values, as `keyword` | split into words, so one word of an address matches it |
| `PhoneUK` fields | spaces removed by `phone_number_analyzer` | split on the spaces |
| `Date` and `DateTime` fields inside `data` | compared and rounded as dates | compared as text, which agrees for whole ISO timestamps only |
| `Number` and `MoneyGBP` fields inside `data` | compared as numbers | compared as text, so `9` sorts above `10` |

Each of those is a query that passes locally and behaves differently in AAT, so a feature or an end-to-end test that leans on exact-value matching of those types should be confirmed in docker mode, or against a real cluster with `RSE_LIB_ES=external`. Closing the gap means reading each case type's field types from the definition store and applying CCD's type-to-mapping table, which is not done here.

The stub searches the data store and any database named in `RSE_LIB_ADDITIONAL_DATABASES`, which covers a decentralised service without further configuration. Set `RSE_LIB_ES_STUB_SOURCES` to a comma separated list of `database[:schema]` if case data lives anywhere else.

It is built for development volumes: there is no index, so every search scans the case tables, and each search opens a connection per source it reads rather than drawing on a pool. A few thousand cases are fine; a database grown over months of local work will be noticeably slower than elasticsearch.

### XUI without docker

Each XUI app is pinned to a commit, shallow cloned into `~/.cftlib` and built once per commit, which takes several minutes the first time. Point cftlib at a checkout you already have to skip the clone:

```sh
RSE_LIB_XUI_DIR=~/code/rpx-xui-webapp ./gradlew bootWithCCD
```

The host's node must satisfy the app's own `engines.node` range, which cftlib checks before cloning or building. `RSE_LIB_NODE` selects a particular node binary, `RSE_LIB_XUI_REF` and `RSE_LIB_XUI_REPO` override the pin, and `RSE_LIB_XUI_REBUILD` forces a rebuild.

Because that build would otherwise run before every test suite, a process mode `cftlibTest` leaves XUI out. A suite that drives the browser asks for it back with `RSE_LIB_XUI=process`.

### Lifetime of the dependencies

Unlike the containers, which are left up between runs, the postgres and XUI processes are shut down with the JVM. What makes a restart fast is the state they leave on disk rather than the processes themselves: the postgres data directory persists, so the server comes back in about a second with its databases intact, and XUI's clone, dependencies and build output are cached, so only the node startup is repeated. `RSE_LIB_CLEAN_BOOT` recreates both.

Cftlib creates the cluster with UTF-8 encoding and the `C` collation, so that what a text comparison answers is the same on every machine rather than following the developer's locale. `initdb` settles that once, for the life of the data directory: a directory made by an earlier cftlib keeps the locale it was created with until `RSE_LIB_CLEAN_BOOT` remakes it.

A JVM killed outright — `kill -9` — gets no chance to shut them down; the control plane's own halting paths stop them first. The next process mode boot recognises what one of its own boots left on these ports: it reuses the postgres, whose state is on disk either way, and stops the XUI, which it then rebuilds and relaunches rather than serve a build it cannot account for. Either way the port is occupied until that boot runs, which will stop the containers binding if you switch back to docker mode in between.

A boot claims XUI's port for as long as it runs, before it starts building, and a second boot that wants the same port is turned away there and then. It has to be: a boot that is still building has not bound the port yet, so without the claim the second boot would find it free, build, lose the race to bind, and go on serving the first boot's XUI with the first boot's environment. Two projects that both want XUI need different `XUI_PORT`s, as they already need different `RSE_LIB_DB_PORT`s. Anything else holding one of these ports is reported rather than used, since serving from a stale container is worse than failing.

### Live reload

[Spring boot's devtools](https://docs.spring.io/spring-boot/docs/current/reference/html/using.html#using.devtools) can be used to fast-reload your application whilst leaving other CFT services running, significantly 
improving the edit-compile-test cycle.

```groovy
dependencies {
  cftlibImplementation 'org.springframework.boot:spring-boot-devtools'
}
```

With spring devtools on the classpath your application will automatically reload as you edit and build your java classes.


### Logging

The cftlib maintains a log file per service in your build directory; `build/cftlib/logs`.

### A preview image

Each release publishes `hmctsprod.azurecr.io/rse/cftlib:<version>`, a base for running your service under cftlib in
one pod, as [hmcts/chart-cftlib](https://github.com/hmcts/chart-cftlib) does. It holds a JDK, node for XUI and what a
process mode boot of that release downloads or builds: the plugin and every feature's service jars in the Gradle cache,
XUI manage cases checked out and built, and the embedded postgres binaries. Manage org is not built. `/app` is empty. Your image copies your build in and
compiles it, which also fetches your own dependencies, so the pod can then boot `--offline`:

```dockerfile
ARG CFTLIB_VERSION
FROM hmctsprod.azurecr.io/rse/cftlib:${CFTLIB_VERSION}
COPY --chown=1000:1000 . /app
RUN ./gradlew --no-daemon classes cftlibClasses cftlibTestClasses writeManifestRuntime writeServiceBusConfig
```

Use the version your build applies the plugin at. With the `hmc` feature, add the hearings services' manifest tasks
(`writeManifesthmc-cft-hearing-service`, `writeManifesthmc-hmi-inbound-adapter`, `writeManifesthmc-hmi-outbound-adapter`),
as the pod would otherwise look the hearings services up at start.

## Building the cftlib

The Cftlib build requires JDK 21 and JDK 25. Docassembly builds with JDK 25,
but its CFTLib artifact targets Java 21. The bundled services run together on JDK 21.

## How the cftlib works

The cftlib uses isolated classloaders to run multiple spring boot applications in a single Java Virtual Machine (JVM).

```mermaid
graph TD;
    boot[Bootstrap classloader]-->app[Your app's classloader];
    boot-->datastore[CCD data store classloader];
    boot-->definition[CCD definition store classloader];
    boot-->etc[etc...];
```

By running each spring boot application in its own classloader dependency conflicts are avoided; each application can have its own unique dependency set.

### Project structure

#### rse-cft-lib-plugin

The cftlib Gradle plugin that configures the build of the consuming project, creating the build tasks, sourcesets etc.

#### lib/

The lib folder contains libraries that are published to the azure artifacts and are consumed as dependencies when running the cftlib.

##### lib/bootstrapper

An application that creates each of the necessary classloaders to run our spring applications and defines the [Cftlib API](lib/bootstrapper/src/main/java/uk/gov/hmcts/rse/ccd/lib/api/CFTLib.java) (but not its implementation). 

This project runs on the system classloader (meaning it is on the classpath to the JVM upon launch). Since the system classloader is parent to the isolated classloaders that run our applications, classes in this project are accessible to all running services.

This project contains the 'control plane'; a coordination class invoked by the cftlib-agent (see next project).

A consequence of being on the system classloader is that this project should be dependency free; any dependencies present on the system classloader would override those in the isolated classloaders leading to potential conflicts.

##### lib/cftlib-agent

Added to the classpath of each spring boot application that the cftlib runs, enabling the injection of new & custom functionality.

For example, to coordinate the boot process a Spring boot event listener detects when each spring boot application is ready and reports it to the bootstrapper control plane.

```mermaid
graph BT;
    boot[Bootstrap classloader <br> ControlPlane::appReady]; 
    app[App <br> libagent]--ApplicationReadyEvent-->boot;
    data[Datastore <br> libagent]--ApplicationReadyEvent-->boot;
    definition[Definition store <br> libagent]--ApplicationReadyEvent-->boot;
    etc[etc]--ApplicationReadyEvent-->boot;
```

##### lib/runtime

A minimal spring boot application that provides the s2s simulator and [CftLibApi implementation](lib/runtime/src/main/java/uk/gov/hmcts/rse/ccd/lib/CFTLibApiImpl.java), located here because they have dependencies (which risk dependency conflicts if placed on the bootstrap classloader).

##### lib/test-runner

Provides integration testing support using a junit runner. 

#### projects/

The CFT projects are found here as git submodules, published as libaries to azure artifacts with some customisation performed using an `init.gradle` script to ensure we reproduce the correct classpath in bootWithCCD.

## Previous prototype ideas

### Run everything as a single Spring boot Application

Rather than running each cft service as an independent spring boot application, run a single spring boot application containing all the application code.

This falls down on the shared classpath; irreconcilable dependency conflicts can arise when two or more services share a dependency for which no mutually compatible version exists.

I encountered this with the Jackson library when prototyping this idea; one CFT service would only work with jackson version X and another with version Y.

pros: 
* Significant further reduction in resource requirements
* Faster boot times

cons: 
* dependency conflicts
* colliding URLs; two different services might define the same URL mappings

### Extract fat jars from CNP pipeline docker images

Copy and run the complete fat jars from the docker images in the hmcts container registries.

cons:
 * Transient images - HMCTS container images are cleared down after a time
 * Classpath injection harder with fat jars

### Optional local integrations

Tasks can request additional integrations with `features 'wa', 'hmc'`, or with
`RSE_LIB_FEATURES=wa,hmc` for one run. With no features, existing service defaults and
consumer overrides are preserved.

| Feature | Provides | Requires |
| --- | --- | --- |
| `camunda` | In-process Camunda engine | |
| `servicebus` | Azure Service Bus emulator | Docker dependency mode, or `RSE_LIB_SERVICEBUS=external` |
| `localServices` | Local dm-store and IDAM compatibility endpoints; data-store system user | Local auth, otherwise has no effect |
| `wa` | Work allocation services and case-event delivery | `camunda`, `localServices` |
| `refData` | A stand-in for the reference data ExUI reads, which the service supplies | Local auth |
| `payments` | Stand-ins for the HMCTS payment service and GOV.UK Pay's hosted card pages, which call the service back when a payment is made | Local auth |
| `hmc` | Hearing service, HMI adapters, and an HMI stand-in answered from a page or tests | `servicebus`, `localServices`, and `refData` with local auth |

For documents alone, set `features 'localServices'` and `authMode = AuthMode.Local`.
This supplies a default `DM_STORE_BASE_URL` and document URL pattern only when the
build has not configured them. If you enable `wa` or `hmc` while running your own
document store, set `DM_STORE_BASE_URL` explicitly. Files live under `build/cftlib/dm-store`; `clean`
removes them. Existing local-auth tasks do not opt into these defaults automatically.

WA reads new case events from CCD and any `database:schema` pairs in
`RSE_LIB_WA_CASE_EVENT_SOURCES`. It replaces the JMS delivery path for local tests;
do not run another publisher for the same WA destination. Events rejected five
times are set aside for that run.

#### Work allocation and hearings with AAT auth

`wa` and `hmc` also run with `authMode = AuthMode.AAT`, against AAT's IDAM and S2S. Cftlib then creates no
users: each feature signs in as an AAT account you name, and the boot fails at once if one is missing.

| Variable | Feature | |
| -------- | ------- | - |
| `RSE_LIB_WA_SYSTEM_USERNAME`, `RSE_LIB_WA_SYSTEM_PASSWORD` | `wa` | WA's system user, `wa-system-user` in the WA key vault. It needs the roles WA's own AAT user has, `caseworker-wa-task-configuration` and the services' system update roles, in AAT IDAM. `RSE_LIB_WA_SYSTEM_USER_ROLES` is not used |
| `RSE_LIB_HMC_SYSTEM_USERNAME`, `RSE_LIB_HMC_SYSTEM_PASSWORD` | `hmc` | An AAT user with the `caseworker` and `hearing-manager` roles. The inbound adapter calls the hearing service as it, and cftlib gives it the `hearing-manager` organisational role assignment under the id AAT's IDAM reports for it (`/o/userinfo`) |
| `RSE_LIB_HMC_IDAM_CLIENT_ID`, `RSE_LIB_HMC_IDAM_CLIENT_SECRET` | `hmc` | An AAT IDAM client that allows the password grant. It signs that user in for cftlib, and cftlib gives it to the inbound adapter as `idam.client.id` and `IDAM_CLIENT_SECRET`, in place of the adapter's own client |
| `IDAM_KEY_HMI_INBOUND_ADAPTER`, `S2S_URL` | `hmc` | The inbound adapter's service auth secret and AAT's service auth provider. Cftlib leases the adapter's service token with them, as `hmc_hmi_inbound_adapter` (a 30 second, 6 digit one time password), for the HMI stand-in's listings, and the adapter accepts it as well as `api_gw`. The adapter reads the secret itself too |
| `IDAM_KEY_CFT_HEARING_SERVICE` | `hmc` | The hearing service's service auth secret. The outbound adapter has none |
| `S2S_SECRET_CASE_EVENT_HANDLER`, `S2S_SECRET_WORKFLOW_API`, `S2S_SECRET_TASK_MONITOR`, `S2S_SECRET_TASK_MANAGEMENT_API` | `wa` | The service auth secrets of the four WA services. The boot fails with AAT auth if any is unset, rather than using the services' placeholder defaults |
| `RSE_LIB_IDAM_OIDC_URL` | all | Optional, AAT auth only. The IDAM host, without `/o` (cftlib strips one), that WA, HMC and data-store discover IDAM through, and the base of every service's `SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_OIDC_ISSUER_URI`, with or without features. Defaults to `https://idam-web-public.aat.platform.hmcts.net`, as AAT deploys WA and HMC. Local auth ignores a value you set and uses `IDAM_API_URL` |
| `RSE_LIB_WA_IDAM_CLIENT_ID`, `RSE_LIB_WA_IDAM_CLIENT_SECRET` | `wa` | The AAT IDAM client case-event-handler, task-monitor and task-management sign WA's system user in with (`WA_IDAM_CLIENT_ID` and `WA_IDAM_CLIENT_SECRET` in those services). Required with AAT auth; local auth uses the services' own defaults |

With AAT auth the work allocation and hearing services, and data-store, discover IDAM through `RSE_LIB_IDAM_OIDC_URL`, which defaults to `https://idam-web-public.aat.platform.hmcts.net` as AAT deploys them. wa-task-monitor's token and userinfo calls follow it too; `IDAM_URL` and `IDAM_API_URL` stay idam-api. With AAT auth cftlib also tells the services which token issuers to accept, as AAT deploys them: for `hmc`,
`OIDC_ISSUER` and, for the HMI inbound adapter, `RSE_LIB_OIDC_ISSUER_FORGEROCK` (`https://forgerock-am.service.core-compute-idam-aat2.internal:8443/openam/oauth2/realms/root/realms/hmcts`),
`OIDC_ISSUER_WEB_PUBLIC` (`https://idam-web-public.aat.platform.hmcts.net/o`) and `OIDC_ISSUER_HMCTS_ACCESS`
(`https://hmcts-access.aat.platform.hmcts.net/o`); for `wa`, `IDAM_SECURITY_ALLOWED_ISSUER_0` to `_2` (the realm,
hmcts-access and web public); and for data-store, with or without features, `OIDC_ALLOWED_ISSUERS` (web public,
hmcts-access and the realm). With local auth data-store accepts the IDAM simulator's issuer. A value already in the environment, such as AAT's, wins. With AAT auth ExUI also calls the local
hearing service when `hmc` is on, and the local task API when `wa` is on, unless the build sets
`XUI_SERVICES_HMC_HEARINGS_COMPONENT_API` or `SERVICES_WORK_ALLOCATION_TASK_API`. The id lookup for the
HMC user retries for five minutes while IDAM is unavailable, and fails at once when IDAM refuses the user or client.
If `RSE_LIB_WA_SYSTEM_USER_ROLES` is set with AAT auth, cftlib warns that it cannot apply it.

With local auth these variables are ignored: the simulator users keep their fixed names and the password
`password`, and the client is `hmi`.

Under AAT auth cftlib's IDAM-simulator-only parts are off. `refData` only runs with local auth, so under AAT auth `hmc` does not bring it, and
ExUI reads AAT's reference data, and calls the hearing service in this JVM when `hmc` is on. `localServices`
does nothing, as its dm-store and IDAM endpoints are not mounted and the data-store system user is AAT's. The
services' own AAT configuration, such as their S2S secrets, still comes from the AAT environment as for other
services.

#### Payments and the GOV.UK Pay stand-in

With `payments` (and `authMode = AuthMode.Local`), the runtime stands in for the HMCTS payment service
(ccpay-payment-app) and for GOV.UK Pay's hosted card pages, on the S2S simulator's port, so a service can take a
payment without a payment service of its own or WireMock stubs. State is in memory and goes when cftlib restarts.

```groovy
bootWithCCD {
    authMode = uk.gov.hmcts.rse.AuthMode.Local
    features 'payments'
}
```

Point the service at it, as it would at ccpay, for example `PAYMENT_API_URL=http://localhost:8489/payments`.
Whatever the service sends as `call_back_url` when it creates a service request is called back, so it should be an
address the cftlib JVM can reach, such as `http://localhost:<service port>/payment-update`. Hosts with underscores,
such as Docker Compose service names, work in `call_back_url` and `return-url`.

Requests are checked as ccpay's DTOs check them, so a request ccpay refuses with a `422` is refused here: the body is
validated before the service request is looked up (`404`), then the amount must match (`417`) and the service request
must not be paid (`412`).

| Endpoint | As ccpay |
| -------- | -------- |
| `GET /payments/health` | |
| `POST /payments/service-request` | Creates a service request, `201` with `service_request_reference` (`YYYY-<13 digits>`). It needs a 16 digit `ccd_case_number`, `fees` (each with a `code` that is not repeated, a `version`, a `calculated_amount` of at most two decimal places and, if given, a positive `volume`), a `case_payment_request` with `action` and `responsible_party`, `case_reference`, `call_back_url` and `hmcts_org_id`. Its amount is the sum of the fees' `calculated_amount`; as in ccpay, a fee need not be positive, but a service request that totals under 0.01 cannot be paid |
| `POST /payments/service-request/{ref}/card-payments` | Starts a card payment: `201` with `payment_reference` (`RC-NNNN-NNNN-NNNN-NNNN`), `external_reference`, `status` `Initiated`, `date_created` and a `next_url` on the hosted pages. It needs `amount`, `currency`, `language` and an http or https `return-url`. A new payment fails the service request's earlier unfinished ones |
| `POST /payments/service-request/{ref}/pba-payments` | Pays by account: `201` with `status` `Success`, and the callback is sent. It needs `amount`, `currency` (`GBP`), `account_number`, `customer_reference`, `idempotency_key` and `organisation_name`. Every account has the funds. A repeat of an `idempotency_key` gets the stored `201` and no second callback, whatever else the repeat says, as in ccpay; another key for a service request that already has a PBA payment, or the key of another service request's payment, is a `409`. ccpay also answers failed PBA payments (insufficient funds, an account on hold or deleted: `402`, `412`, `410`), which are not simulated |
| `GET /payments/card-payments/{internalReference}/status` | The payment's `status`: `Initiated`, `Success`, or `Failed`, which is what ccpay makes of GOV.UK Pay's failed, cancelled and error. Each read also sends the callback, below. The internal reference is in the hosted pages' return, below |

Amounts are returned and sent with two decimal places, as ccpay stores them.

The user pays at `next_url` (`/payment-web/card-payment/{internalReference}`), which looks as GOV.UK Pay's pages do,
with the vendored govuk-frontend stylesheet and no fonts or crest. These cards are accepted, as in GOV.UK Pay's sandbox:

| Card number | Result |
| ----------- | ------ |
| `4444333322221111`, `4242424242424242`, `4111111111111111`, and the other GOV.UK Pay sandbox cards that authorise a payment (listed in [`Payments`](cftlib/lib/runtime/src/main/java/uk/gov/hmcts/rse/ccd/lib/Payments.java)) | The user reviews and confirms the payment |
| `4000000000000002`, `4000000000000069`, `4000000000000127` | Declined |
| Any other number, such as `4000000000000119` | A technical problem |

Declined, a technical problem and cancelling (the "Cancel payment" link) leave the payment `Failed`; confirming makes it
`Success` and pays the service request. Either way the user goes back to the service at
`<return-url>/<internalReference>/confirmation?language=en` (`cy` for Welsh, joined with `&` if the URL has a query), as
ccpay builds it, and the service reads the payment's status by that internal reference. A form or confirmation
submitted again once the payment has finished sends the user back to the service the same way. Everything the user
types or the service sent that a page echoes is HTML-escaped.

The service is called back as ccpay does it, by `ccpay-callback-function`: a `PUT` to its `call_back_url`, with a
`ServiceAuthorization` of a token for `payment_app` from the S2S simulator. A card payment's callback is sent each time
its status is read, whatever the status, so it reaches the service after the user is back, and `service_request_status`
is `Paid` once the service request is paid and `Not paid` otherwise, for an initiated, declined, failed or cancelled
payment. A PBA payment's callback is sent when it is made. Callbacks are delivered in the background, and tried up to
five times with backoff if the service refuses them or cannot be reached. The body is

```json
{
  "service_request_reference": "2026-1785000000000",
  "ccd_case_number": "1234567890123456",
  "service_request_amount": 25.00,
  "service_request_status": "Paid",
  "payment": {
    "payment_amount": 25.00,
    "payment_reference": "RC-1234-5678-9012-3456",
    "payment_method": "card",
    "case_reference": "the service's case_reference",
    "account_number": ""
  }
}
```

`payment_method` is `payment by account` for PBA, with the `account_number`.

If the browser reaches the runtime by another address than the service does, set `RSE_LIB_PAYMENTS_WEB_URL` to the one
the browser uses and `next_url` is built on it. It must be a scheme, host and port only: the hosted pages' own links
start at the root, so a proxy that serves the runtime under a path prefix is not supported.

Manage Case's Service Request tab and Pay by account call the payment service through XUI's `SERVICES_PAYMENTS_URL`,
which cftlib still points at AAT's payment-api. The stand-in serves what a service calls, not the reads and
account payments that XUI makes, so with `payments` only a service's own payments reach it.

#### Hearings and the HMI stand-in

With `hmc`, the hearing service and both HMI adapters run in this JVM, and HMC sends hearing
requests to a stand-in for HMI and List Assist in the runtime, at `http://localhost:8489/hmi`
(the runtime is on `RSE_LIB_S2S_PORT`). The stand-in accepts each request, so HMC moves the
hearing to `AWAITING_LISTING`, and then waits to be told how List Assist answers it. With
local auth, ExUI's hearings calls go to this HMC too, unless the build sets
`XUI_SERVICES_HMC_HEARINGS_COMPONENT_API`.

To answer a hearing by hand, open `http://localhost:8489/hmi` in a browser. It lists each
hearing HMC has sent a request for, newest first, with its status in HMC, and offers the
answers HMC accepts in that status. The requests are kept under `build/cftlib/hmi`
(`RSE_LIB_HMI_DIR`), so the page still lists them after a restart; `clean` removes them.
They belong to HMC's database: when it's recreated, by a clean boot or by removing its
volume, the requests for its old hearings are dropped, as HMC numbers new hearings from the
start again. Without `RSE_LIB_HMI_DIR`, outside the Gradle plugin, they're kept in memory.

| Answer | When | HMC moves the hearing to |
| --- | --- | --- |
| List, at the UK time given (by default the first working day the request allows, at 10:00 or the time it asks for) | Awaiting listing, or updated | `LISTED` |
| Confirm cancellation | Cancellation requested | `CANCELLED` |
| Cannot list, with an error code and description | Any of the above | `EXCEPTION` |

A listing uses the venue, duration and judge from the hearing's latest request. Times on the
page and in `start` are UK time; HMC keeps them in UTC, so a hearing listed at 10:00 in July
is 09:00 in HMC. The page can
also have HMI reject the next request, for any case or one case, with a 400, which HMC puts
in `EXCEPTION`. Refresh the page to see HMC's status after answering.

To have HMI answer by itself, as List Assist would after listing a hearing, turn on automatic
responses on the page, call `setHmiAutoRespond(true)` on `CFTLib`, or set
`RSE_LIB_HMI_AUTO_RESPOND=true` on the task. HMI then lists new
and amended hearings, and confirms cancellations, once HMC has recorded that it accepted the
request.

The page's actions are also an API, for scripts and UI tests. Each takes form or query
parameters and returns `202`, or `400` with a message; a browser is sent back to the page.

| Request | Parameters |
| --- | --- |
| `GET /hmi/requests` | The hearings as JSON |
| `POST /hmi/requests/{hearingId}/listing` | `start`, optional, such as `2026-12-01T10:00` |
| `POST /hmi/requests/{hearingId}/cancellation` | |
| `POST /hmi/requests/{hearingId}/exception` | `errorCode` and `description`, optional |
| `POST /hmi/rejections` | `caseReference`, `errorCode` and `description`, optional |
| `POST /hmi/auto-respond` | `enabled`, `true` or `false` |

```shell
curl -X POST http://localhost:8489/hmi/requests/2000000123/listing -d start=2026-12-01T10:00
```

Tests running in the cftlib JVM can use the Java API instead: `sendHmiListing`,
`rejectNextHmiRequest` and `getHmiRequests` on `CFTLib`.

A service that requests hearings declares itself with `addHearingsService` in a
[`CFTLibBootConfigurer`](#configuring-cftlib-before-it-starts). Two things follow:

- ExUI shows the Hearings tab on the jurisdiction's cases, to users with the `hearing-viewer`,
  `listed-hearing-viewer` or `hearing-manager` role, and its hearing journeys call the service's
  hearings component in this JVM. ExUI shows the tab only for jurisdictions and case types in a
  list compiled into it, so cftlib loads a script into ExUI's node process that adds the
  jurisdiction, for any case type, to that list, to `HEARINGS_JURISDICTIONS`, and to
  `services.hearings.<jurisdiction>.serviceApi`. A jurisdiction ExUI lists already, as it does
  CIVIL for the `CIVIL` case type only, gets its other case types too. The script reads ExUI's
  config files for the defaults and the variables' names, so a newer ExUI is followed. A build
  that sets the hearings component itself keeps it, and ExUI's log says so: in the variable ExUI
  reads for it, such as `RSE_LIB_XUI_ENV_SERVICES_HEARINGS_COMPONENT_API_IAC` for IA or
  `XUI_SERVICES_HEARINGS_COMPONENT_API_PRIVATELAW`, or in `RSE_LIB_XUI_ENV_NODE_CONFIG`.
- The Service Bus emulator gets a subscription to HMC's `hmc-to-cft` topic that receives the
  service's hearing updates, filtered by its HMCTS service ids as in an environment. It's named
  `hmc-to-<jurisdiction>-subscription` unless `withSubscription` names it, and it wins over a
  subscription of the same name in a `RSE_LIB_SERVICEBUS_CONFIG` file. Use `withSubscription` to
  give the name the application is configured to read, where that isn't the default, as with
  `ST_CIC`'s `hmc-to-st_cic-subscription`. With `RSE_LIB_HMC_TO_CFT_CONNECTION_STRING` set, HMC
  publishes to the real topic instead and this subscription receives nothing: create the
  service's subscription, with the same filter, on that topic.

#### Running the Service Bus emulator outside cftlib

`RSE_LIB_SERVICEBUS=external` makes cftlib use a Service Bus emulator you run yourself, in either
dependency mode, which is how `servicebus` and `hmc` work in process mode. Cftlib does not start the
emulator. It waits for `http://<RSE_LIB_SERVICEBUS_HOST>:<SERVICEBUS_HTTP_PORT>/health`, then opens the
Service Bus gate, and services and tests connect as they do to cftlib's own emulator, with
`RSE_LIB_SERVICEBUS_CONNECTION_STRING`. Without it, process mode with these features fails at boot.

| Variable | Default | |
| -------- | ------- | - |
| `RSE_LIB_SERVICEBUS` | `docker` | `docker` starts the emulator with compose, `external` leaves it to you |
| `RSE_LIB_SERVICEBUS_HOST` | `localhost` | Host of the emulator, for the health check and the connection string. Used only with `external`. AMQP is port 5672, which Azure SDKs other than .NET assume |
| `SERVICEBUS_HTTP_PORT` | `5300` | The emulator's health port |
| `RSE_LIB_HMC_TO_CFT_CONNECTION_STRING`, `RSE_LIB_HMC_TO_CFT_TOPIC` | the emulator, `hmc-to-cft` | Where `hmc` publishes hearing updates for services. Set both, to a real Service Bus topic, when your service should read it from one, for example a client the emulator does not support, such as JMS. HMC's queues to and from HMI stay on the emulator, which must still run. Create the topic and your service's subscription yourself |

Run two containers, as in cftlib's compose file, with the same password in both:

| Container | Image | Environment |
| --------- | ----- | ----------- |
| SQL Server | `mcr.microsoft.com/mssql/server:2022-CU27-ubuntu-22.04` (amd64 only) | `MSSQL_SA_PASSWORD`, `ACCEPT_EULA=Y` |
| Service Bus emulator | `mcr.microsoft.com/azure-messaging/servicebus-emulator:2.0.1` | `SQL_SERVER` (the SQL Server's host), `MSSQL_SA_PASSWORD`, `ACCEPT_EULA=Y`, `SQL_WAIT_INTERVAL=60`; ports 5672 and 5300 |

The emulator reads its entities from `/ServiceBus_Emulator/ConfigFiles/Config.json` as it starts, so it
needs the file first. `./gradlew writeServiceBusConfig` writes the one cftlib would have written, to
`build/cftlib/servicebus/Config.json`: the entities of the task's features, HMC's subscriptions for the hearings
services your `CFTLibBootConfigurer`s add, and the files in `RSE_LIB_SERVICEBUS_CONFIG`. It reads the configurers of
the application and of the `cftlibTest` source set, as a `cftlibTest` boot does, so a hearings service that only a
test adds gets its subscription too, which a `bootWithCCD` boot would not declare. Give it the same `features` and
environment as the cftlib task, and mount the file into the emulator:

```groovy
writeServiceBusConfig {
    features 'hmc'
    environment 'RSE_LIB_SERVICEBUS_CONFIG', file('src/cftlib/servicebus.json').path
}
```

Cftlib does not restart or reload the emulator, so rewrite the file and restart the emulator when the entities
change. In a Kubernetes pod, run the two as sibling containers on localhost, with `SQL_SERVER` as `localhost`,
the file in a shared volume written by an init step, and `RSE_LIB_DEPENDENCY_MODE=process RSE_LIB_SERVICEBUS=external`
on the cftlib task.

#### Reference data

With `refData`, the runtime stands in for the reference data ExUI reads for case flags, case
links and its hearing journeys: rd-commondata-api's lists of values and case flags,
rd-location-ref-api's court venues and regions, and rd-judicial-api's judges. ExUI's URLs for them point at
the runtime, unless the build sets them (`SERVICES_PRD_COMMONDATA_API`,
`SERVICES_PRD_LOCATION_API`, `SERVICES_LOCATION_API`, `SERVICES_LOCATION_REF_API_URL`,
`SERVICES_PRD_JUDICIAL_API` and `SERVICES_CASE_JUDICIAL_API`). `hmc` turns it on.

The service supplies the data with `CFTLib` in its `CFTLibConfigurer`:

| Method | Answers |
| --- | --- |
| `setCommonDataList(serviceId, category, ListValue...)` | `GET /refdata/commondata/lov/categories/{category}`. A null service id gives the list every service without its own gets |
| `setCaseFlags(serviceId, CaseFlag...)` | `GET /refdata/commondata/caseflags/service-id={id}` |
| `addCourtVenues(CourtVenue...)` | `GET /refdata/location/court-venues`, `/venue-search` by name, site, address or postcode, and `/services` by service code, which ExUI reads for a work allocation user's locations. `GET /refdata/location/regions` gives the regions the venues name, as rd-location-ref-api does: all of them without a parameter or for `regionId=ALL`, 404 when none match the ids or descriptions asked for, and 400 for both parameters |

```java
lib.setCommonDataList("AAA7", "HearingType",
    ListValue.of("AAA7-TRI", "Trial", "Treial"),
    ListValue.of("AAA7-DIS", "Disposal Hearing"));
lib.setCaseFlags("AAA7",
    CaseFlag.category("Party",
        CaseFlag.flag("PF0002", "Vulnerable user").relevantToHearings(),
        CaseFlag.category("Reasonable adjustment",
            CaseFlag.flag("RA0019", "Step free / wheelchair access").relevantToHearings())));
lib.addCourtVenues(CourtVenue.of("20262", "Central London County Court", "10").inRegion("1", "London"));
```

A list's order is the order the values are given in, and a value's children, such as a case
type's sub-types, are given with `withChildren`. A flag's path, and whether it's a parent, follow
from where it is in the tree. Each method also takes a JSON string, the body the real API returns,
so a response saved from AAT, or a stub a service shares with its other environments, can be used
as it is. JSON that isn't a response of that kind fails the call: case flags that are neither an
array of flags nor `flags[0].FlagDetails`, a list that is neither rows nor `list_of_values`, or a
venue without an `epimms_id`. A list's rows are of the category it's given as, so a saved
response of another category fails too, as does more than one JSON value.

A site has a venue for each of its court types, so a venue is the same venue as another when its
ePIMMS id and court type are. A venue given in Java takes its ePIMMS id as its `court_venue_id`.
When devtools restarts the application, what its `CFTLibConfigurer`s gave before is forgotten as
they run again, so a list, flag or venue taken out of them goes, as does everything when no
configurer is left. What a configurer gives from a thread of its own belongs to its application
while only that application's configurers are running.

The data can also be files under `src/cftlib/refdata` (`RSE_LIB_REFDATA_DIR`), which are read on
each request, so an edit applies without a restart. Each file is either the body the real API
returns or the same rows as a JSON array. What's given with `CFTLib` replaces the files': a
service's case flags replace its file, a list, even an empty one, replaces the file's lists of the
same categories, including its children's, for the same service, and a venue replaces the file's rows for the same
site and court type. Every other row of `court-venues.json` is served.

| File | Holds | Answers |
| --- | --- | --- |
| `lov/<category>.json` | Values of the category for any service, each naming it in `service_id`, or none for every service | `GET /refdata/commondata/lov/categories/{category}` |
| `lov/<service id>/<category>.json` | Values of the category for the service, such as `lov/AAA7/HearingType.json` | The same |
| `caseflags/<service id>.json` | The service's case flags | `GET /refdata/commondata/caseflags/service-id={id}` |
| `court-venues.json` | Court venues | `GET /refdata/location/court-venues`, `/venue-search` by name, site, address or postcode, and `/services` by service code, which ExUI reads for a work allocation user's locations. The regions they name answer `GET /refdata/location/regions` |

The lists of values are answered as rd-commondata-api answers them: a service's own values, or the
values for every service if it has none, by `parentCategory`, `parentKey` and `key`, with
`child_nodes` for `isChildRequired=Y`. A value's `child_nodes` in a file are values too. A
category no file has is an empty list, where rd-commondata-api would answer 404, so a journey
reading a list the service hasn't supplied still works. Case flags are filtered by `flag-type`,
`welsh-required` and `available-external-flag` as rd-commondata-api filters them, and a service
with no file gets its 404.

Judges are the IDAM users the service names in its `CFTLibConfigurer`, so the judges ExUI offers
are the judges people sign in as. A hearing request names a judge by personal code:

```java
lib.createIdamUser(IdamUser.quickLogin("Judges", "Amy", "Powell", "judge@example.com", "caseworker", "judge"));
lib.createJudicialUser("judge@example.com", "9000001");
```

`POST /refdata/judicial/users` finds them by `sidam_ids`, `object_ids` or `personal_code`, and
`POST /refdata/judicial/users/search` by a `searchString` in their name or email.

To take values from AAT, save its response, to a file under `RSE_LIB_REFDATA_DIR` or one the
configurer reads, for example on the VPN with an IDAM token and an S2S token for a service
rd-commondata-api accepts:

```shell
curl -H "Authorization: Bearer $IDAM_TOKEN" -H "ServiceAuthorization: $S2S_TOKEN" \
  "http://rd-commondata-api-aat.service.core-compute-aat.internal/refdata/commondata/lov/categories/HearingType?serviceId=AAA7&isChildRequired=Y" \
  > src/cftlib/refdata/lov/AAA7/HearingType.json
```
