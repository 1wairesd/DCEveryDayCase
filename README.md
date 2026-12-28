Spigot plugin - [DCEveryDayCase](https://www.spigotmc.org/resources/dceverydaycase.123912/)

The plugin never waits on DonateCase or on its own database from the server thread. Limits of the
third-party API and the recommended PostgreSQL settings are documented in
[docs/donatecase-limits.md](docs/donatecase-limits.md).

## API

> Maven
```xml
<repository>
    <id>jitpack.io</id>
    <url>https://jitpack.io</url>
</repository>
```
```xml
<dependency>
    <groupId>com.wairesd.dceverydaycase</groupId>
    <artifactId>api</artifactId>
    <version>2.2</version>
    <scope>provided</scope>
</dependency>
```
> Gradle
```groovy
maven {
    name = "jitpack.io"
    url = "https://jitpack.io"
}
```
```groovy
compileOnly("com.wairesd.dceverydaycase:api:2.2")
```
