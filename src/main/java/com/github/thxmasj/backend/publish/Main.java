package com.github.thxmasj.backend.publish;

import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The command line of the tool. Each command publishes what a release built and reports it, to the console and, in
 * a workflow of GitHub Actions, to the step summary and the outputs of the step.
 */
public final class Main {

  static final String USAGE = """
      Usage: publish <command> [options]

      Commands:
        push-image    Pushes an image that a build wrote as an OCI image layout to registries
                        --layout <dir>          the OCI image layout, from
                                                docker buildx build --output type=oci,dest=<dir>,tar=false
                        --to <image>            where to push it, such as ghcr.io/<owner>/<name>:<tag>, once for each
                        --label <name>=<value>  a label that each image of the layout must have, once for each
        copy-image    Copies a published image to registries, by digest, without changing it
                        --from <image>          the image, such as ghcr.io/<owner>/<name>@sha256:<hex> or :<tag>
                        --to <image>            where to copy it, once for each
        digest        Prints each image pinned by the digest its tag names now
                        <image>...
        deploy-maven  Deploys the jars and poms staged with
                      mvn deploy -DaltDeploymentRepository=staging::file:<dir>
                        --staging <dir>         the staged repository
                        --repository <id>=<url> a Maven repository to deploy to, such as
                                                github=https://maven.pkg.github.com/<owner>/<repo>, once for each,
                                                with the login in PUBLISH_<ID>_USERNAME and PUBLISH_<ID>_PASSWORD
                        --central               publish to Maven Central through the Central Portal, with a user token
                                                in PUBLISH_CENTRAL_USERNAME and PUBLISH_CENTRAL_PASSWORD, signed with
                                                the key in PUBLISH_GPG_KEY and its passphrase in PUBLISH_GPG_PASSPHRASE
                        --central-publishing automatic|user-managed
                                                whether the Portal publishes the bundle once it is valid (the default)
                                                or waits for someone to publish it there
                        --central-timeout <minutes>
                                                how long to wait for the Portal (default 60)
                        --name <name>           the name of the bundle in the Portal (default the first artifact)

      Options of every command:
        --attempts <n>         how many times to try a request to a registry that fails in a way that passes (default 4)
        --retry-delay <s>      how long to wait before the second attempt, longer before each next one (default 30)

      The logins to the registries are those of docker login, in $DOCKER_CONFIG/config.json or ~/.docker/config.json.
      """;

  private Main() {
  }

  public static void main(String[] args) {
    System.exit(run(args, System.getenv(), System.out, System.err));
  }

  static int run(String[] args, Map<String, String> environment, PrintStream out, PrintStream err) {
    if (args.length == 0 || args[0].equals("--help") || args[0].equals("-h")) {
      (args.length == 0 ? err : out).print(USAGE);
      return args.length == 0 ? 2 : 0;
    }
    try {
      Options options = Options.parse(args);
      Actions actions = Actions.of(environment);
      switch (options.command()) {
        case "push-image" -> pushImage(options, environment, actions, out);
        case "copy-image" -> copyImage(options, environment, actions, out);
        case "digest" -> digest(options, environment, actions, out);
        case "deploy-maven" -> deployMaven(options, environment, actions, out);
        default -> throw new UsageException("Unknown command " + options.command());
      }
      return 0;
    } catch (UsageException e) {
      err.println(e.getMessage());
      err.println();
      err.print(USAGE);
      return 2;
    } catch (RuntimeException e) {
      err.println("::error::" + e.getMessage());
      return 1;
    }
  }

  private static void pushImage(Options options, Map<String, String> environment, Actions actions, PrintStream out) {
    options.allow("layout", "to", "label", "attempts", "retry-delay");
    OciLayout layout = OciLayout.open(Path.of(options.single("layout")));
    List<ImageReference> targets = options.all("to").stream().map(ImageReference::parse).toList();
    if (targets.isEmpty()) {
      throw new UsageException("push-image needs --to");
    }
    Map<String, String> labels = new LinkedHashMap<>();
    for (String label : options.all("label")) {
      int equals = label.indexOf('=');
      if (equals < 1) {
        throw new UsageException("--label takes <name>=<value>, not " + label);
      }
      labels.put(label.substring(0, equals), label.substring(equals + 1));
    }
    Images images = images(options, environment, out);
    images.checkLabels(layout, labels);
    List<String> pinned = new ArrayList<>();
    String digest = null;
    for (ImageReference target : targets) {
      digest = images.push(layout, target);
      pinned.add(target.pinned(digest));
      actions.summary("Published `" + target + "` as `" + target.pinned(digest) + "`");
    }
    actions.output("digest", digest);
    actions.output("images", String.join(" ", pinned));
  }

  private static void copyImage(Options options, Map<String, String> environment, Actions actions, PrintStream out) {
    options.allow("from", "to", "attempts", "retry-delay");
    ImageReference source = ImageReference.parse(options.single("from"));
    List<ImageReference> targets = options.all("to").stream().map(ImageReference::parse).toList();
    if (targets.isEmpty()) {
      throw new UsageException("copy-image needs --to");
    }
    Images images = images(options, environment, out);
    List<String> pinned = new ArrayList<>();
    String digest = null;
    for (ImageReference target : targets) {
      digest = images.copy(source, target);
      pinned.add(target.pinned(digest));
      actions.summary("Copied `" + source + "` to `" + target + "` as `" + target.pinned(digest) + "`");
    }
    actions.output("digest", digest);
    actions.output("images", String.join(" ", pinned));
  }

  private static void digest(Options options, Map<String, String> environment, Actions actions, PrintStream out) {
    options.allow("attempts", "retry-delay");
    if (options.arguments().isEmpty()) {
      throw new UsageException("digest needs an image");
    }
    Images images = images(options, environment, System.err);
    List<String> pinned = new ArrayList<>();
    for (String argument : options.arguments()) {
      ImageReference image = ImageReference.parse(argument);
      pinned.add(image.pinned(images.digest(image)));
    }
    pinned.forEach(out::println);
    actions.output("images", String.join(" ", pinned));
  }

  private static void deployMaven(Options options, Map<String, String> environment, Actions actions, PrintStream out) {
    options.allow("staging", "repository", "central", "central-publishing", "central-timeout", "central-url",
        "central-poll", "name", "attempts", "retry-delay");
    StagedRepository staged = StagedRepository.open(Path.of(options.single("staging")));
    List<MavenDeployer.Repository> repositories = new ArrayList<>();
    for (String repository : options.all("repository")) {
      int equals = repository.indexOf('=');
      if (equals < 1) {
        throw new UsageException("--repository takes <id>=<url>, not " + repository);
      }
      String id = repository.substring(0, equals);
      String variable = "PUBLISH_" + id.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_");
      repositories.add(new MavenDeployer.Repository(
          id,
          repository.substring(equals + 1),
          blankToNull(environment.get(variable + "_USERNAME")),
          blankToNull(environment.get(variable + "_PASSWORD"))
      ));
    }
    boolean central = options.flag("central");
    if (repositories.isEmpty() && !central) {
      throw new UsageException("deploy-maven needs --repository or --central");
    }
    // Everything that can be checked before anything is published
    CentralPortal portal = null;
    if (central) {
      CentralPortal.checkRequiredFiles(staged);
      Signer signer = Signer.of(required(environment, "PUBLISH_GPG_KEY"),
          environment.getOrDefault("PUBLISH_GPG_PASSPHRASE", ""));
      portal = new CentralPortal(
          URI.create(options.optional("central-url", CentralPortal.URL)),
          required(environment, "PUBLISH_CENTRAL_USERNAME"),
          required(environment, "PUBLISH_CENTRAL_PASSWORD"),
          signer,
          Duration.ofSeconds(Long.parseLong(options.optional("central-poll", "10"))),
          Duration.ofMinutes(Long.parseLong(options.optional("central-timeout", "60"))),
          out
      );
    }
    MavenDeployer deployer = new MavenDeployer(out);
    Set<String> coordinates = new LinkedHashSet<>();
    staged.artifacts().forEach(a -> coordinates.add(a.groupId() + ":" + a.artifactId() + ":" + a.version()));
    for (MavenDeployer.Repository repository : repositories) {
      deployer.deploy(staged, repository);
      coordinates.forEach(c -> actions.summary("Deployed `" + c + "` to " + repository.id()));
    }
    if (portal != null) {
      StagedRepository.Artifact first = staged.artifacts().getFirst();
      String name = options.optional("name", first.groupId() + ":" + first.artifactId() + ":" + first.version());
      CentralPortal.Publishing publishing = switch (options.optional("central-publishing", "automatic")) {
        case "automatic" -> CentralPortal.Publishing.AUTOMATIC;
        case "user-managed" -> CentralPortal.Publishing.USER_MANAGED;
        default -> throw new UsageException("--central-publishing is automatic or user-managed");
      };
      String deployment = portal.publish(staged, name, publishing);
      String how = publishing == CentralPortal.Publishing.AUTOMATIC ? "Published" : "Validated, to be published in the Portal,";
      coordinates.forEach(c -> actions.summary(how + " `" + c + "` to Maven Central (deployment " + deployment + ")"));
    }
    actions.output("coordinates", String.join(" ", coordinates));
  }

  private static Images images(Options options, Map<String, String> environment, PrintStream log) {
    Retry retry = new Retry(
        Integer.parseInt(options.optional("attempts", "4")),
        Duration.ofSeconds(Long.parseLong(options.optional("retry-delay", "30"))),
        log
    );
    return new Images(new RegistryClient(RegistryCredentials.fromDockerConfig(environment), retry), log);
  }

  private static String required(Map<String, String> environment, String name) {
    String value = blankToNull(environment.get(name));
    if (value == null) {
      throw new IllegalArgumentException("The environment variable " + name + " is not set");
    }
    return value;
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  /** A command line the tool doesn't understand, which it answers with the usage. */
  static final class UsageException extends RuntimeException {

    UsageException(String message) {
      super(message);
    }
  }

  /** The command, the options as {@code --name value} or {@code --flag}, and the other arguments. */
  record Options(String command, Map<String, List<String>> options, List<String> arguments) {

    private static final Set<String> FLAGS = Set.of("central");

    static Options parse(String[] args) {
      Map<String, List<String>> options = new LinkedHashMap<>();
      List<String> arguments = new ArrayList<>();
      for (int i = 1; i < args.length; i++) {
        String arg = args[i];
        if (arg.startsWith("--")) {
          String name = arg.substring(2);
          String value;
          int equals = name.indexOf('=');
          if (equals >= 0) {
            value = name.substring(equals + 1);
            name = name.substring(0, equals);
          } else if (FLAGS.contains(name)) {
            value = "true";
          } else if (i + 1 < args.length) {
            value = args[++i];
          } else {
            throw new UsageException("--" + name + " needs a value");
          }
          options.computeIfAbsent(name, n -> new ArrayList<>()).add(value);
        } else {
          arguments.add(arg);
        }
      }
      return new Options(args[0], options, arguments);
    }

    void allow(String... names) {
      Set<String> allowed = Set.of(names);
      for (String name : options.keySet()) {
        if (!allowed.contains(name)) {
          throw new UsageException(command + " has no option --" + name);
        }
      }
      if (!command.equals("digest") && !arguments.isEmpty()) {
        throw new UsageException(command + " takes no arguments, but was given " + String.join(" ", arguments));
      }
    }

    String single(String name) {
      List<String> values = all(name);
      if (values.size() != 1) {
        throw new UsageException(command + " needs --" + name + " once");
      }
      return values.getFirst();
    }

    String optional(String name, String defaultValue) {
      List<String> values = all(name);
      if (values.size() > 1) {
        throw new UsageException(command + " takes --" + name + " once");
      }
      return values.isEmpty() ? defaultValue : values.getFirst();
    }

    List<String> all(String name) {
      return options.getOrDefault(name, List.of());
    }

    boolean flag(String name) {
      return options.containsKey(name);
    }
  }
}
