package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.test.context.ActiveProfiles;

/** No cron configured (no approved default time, PRD §2.3): no delta schedule; test profile has no workers. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class)
@ActiveProfiles("test")
class SchedulingDisabledTest {
  @Autowired ApplicationContext ctx;
  @Autowired ScheduledAnnotationBeanPostProcessor scheduled;

  @Test
  void nothingIsScheduledAndNoWorkerPoolStartsByDefault() {
    assertThat(scheduled.getScheduledTasks().stream().map(ScheduledTask::getTask)).noneMatch(CronTask.class::isInstance);
    assertThat(ctx.getBeansOfType(TaskWorkers.class)).isEmpty();
    assertThat(ctx.getBeansOfType(DeltaScheduler.class)).hasSize(1);
  }
}
