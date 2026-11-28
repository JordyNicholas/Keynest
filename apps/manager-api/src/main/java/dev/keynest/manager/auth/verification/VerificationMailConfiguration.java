package dev.keynest.manager.auth.verification;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Construction does not connect, claim a job, send a message or change core health. */
@Configuration(proxyBeanMethods = false)
class VerificationMailConfiguration {
  @Bean(destroyMethod = "close")
  SmtpVerificationMail verificationMail(Environment environment) {
    return new SmtpVerificationMail(VerificationMailSettings.read(environment::getProperty));
  }
  @Bean(destroyMethod = "close")
  @Conditional(Configured.class)
  VerificationDeliverySchedule verificationDeliverySchedule(VerificationDispatcher dispatcher) {
    return new VerificationDeliverySchedule(dispatcher);
  }
  static final class Configured implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
      return VerificationMailSettings
        .read(context.getEnvironment()::getProperty).readiness == VerificationMail.Readiness.READY;
    }
  }
}
