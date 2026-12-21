package dev.keynest.manager.tools;

import dev.keynest.manager.config.PublicToolsProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PublicToolsSettingTest {

  @Test
  void onlyTheThreeDocumentedValuesAreAccepted() {
    var properties = new PublicToolsProperties();
    assertThat(properties.getPublicAccess()).isEqualTo(PublicToolsProperties.Access.ON);
    properties.setPublicAccess("signed-in");
    assertThat(properties.getPublicAccess()).isEqualTo(PublicToolsProperties.Access.SIGNED_IN);
    properties.setPublicAccess("off");
    assertThat(properties.getPublicAccess()).isEqualTo(PublicToolsProperties.Access.OFF);
    properties.setPublicAccess("on");
    assertThat(properties.getPublicAccess()).isEqualTo(PublicToolsProperties.Access.ON);
    for (String value : new String[]{"", "true", "false", "OFF", "signedin", "signed_in", " off", "Signed-In", null})
      assertThatThrownBy(() -> properties.setPublicAccess(value)).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must be on, signed-in or off");
  }
}
