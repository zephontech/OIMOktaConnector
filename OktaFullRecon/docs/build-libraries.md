# Local OIG build libraries

The OIG-specific JARs used to compile this plugin are not redistributed in
this repository. The POM expects the OIG artifacts to be installed in the
developer's local Maven repository.

- `oim12c:oimclient:12c`, `oim12c:xlScheduler:12c`,
  `org.identityconnectors:icf-oim-intg:1.5.0`, and
  `org.identityconnectors:connector-framework:1.5.0` provide the OIG/ICF
  compile APIs. They are `provided` dependencies; OIG supplies them at runtime.
- Use the Java 8 compatible OIG 12c `oimclient` artifact. The separate
  `com.oracle.oim:oimclient:12.2.1.4.0` artifact in some local repositories
  may contain Java 17 bytecode and cannot compile this Java 8 project.
- The small OIM helper source needed by these tasks is included under
  `src/main/java/tech/zephon/`.
