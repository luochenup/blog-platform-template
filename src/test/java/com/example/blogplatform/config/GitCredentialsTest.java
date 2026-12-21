package com.example.blogplatform.config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.assertj.core.api.Assertions.*;
class GitCredentialsTest {
 @TempDir Path temp;
 @Test void askpassOnlySuppliesTokenToTheExactGitHubHost() throws Exception {
  var props=new PlatformProperties();props.setDataDir(temp.toString());var workspace=new WorkspaceService(props);workspace.prepare();
  LocalSettingsStore.writePrivate(GitCredentials.tokenFile(workspace),"example-secret-token".getBytes());
  var builder=new ProcessBuilder();GitCredentials.configure(builder,workspace);
  String helper=builder.environment().get("GIT_ASKPASS");
  for(String host:new String[]{"github.com.evil.invalid","other.example","github.com:443.evil.invalid"}) {
   var check=new ProcessBuilder(helper,"Password for 'https://x-access-token@"+host+"': ");check.environment().putAll(builder.environment());var p=check.start();
   assertThat(new String(p.getInputStream().readAllBytes())).isEmpty();assertThat(p.waitFor()).isNotZero();
  }
  var check=new ProcessBuilder(helper,"Password for 'https://x-access-token@github.com': ");check.environment().putAll(builder.environment());var p=check.start();
  assertThat(new String(p.getInputStream().readAllBytes())).isEqualTo("example-secret-token");assertThat(p.waitFor()).isZero();
 }
}
