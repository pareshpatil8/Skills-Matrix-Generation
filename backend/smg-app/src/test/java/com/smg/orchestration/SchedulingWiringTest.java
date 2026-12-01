package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import com.smg.ingest.gitlab.GitLabCollector;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.test.context.ActiveProfiles;

/** Own database, workers and cron switched on: the real wiring end to end. */
@SpringBootTest(classes = com.smg.app.SmgApplication.class, properties = {"smg.worker.enabled=true",
    "smg.scheduler.delta-cron=0 0 3 * * *", "spring.datasource.url=jdbc:h2:mem:wiring;MODE=Oracle;DB_CLOSE_DELAY=-1"})
@ActiveProfiles("test")
class SchedulingWiringTest {
  @Autowired ApplicationContext ctx;
  @Autowired TaskEngine engine;
  @Autowired JdbcClient jdbc;
  @Autowired ScheduledAnnotationBeanPostProcessor scheduled;

  @Test
  void gitlabIsRegisteredAndWorkersRunAndTheCronIsOnlyActiveWhenConfigured() throws Exception {
    Map<String, TaskHandler> handlers = ctx.getBeansOfType(TaskHandler.class);
    assertThat(handlers.values()).extracting(TaskHandler::taskType)
        .containsExactlyInAnyOrder(GitLabCollector.TASK_TYPE, com.smg.identity.AttributionTask.TASK_TYPE,
            com.smg.extract.ExtractionTask.TASK_TYPE, "GIT_FETCH_DIFF", com.smg.ingest.sonar.SonarCollectTask.TASK_TYPE, com.smg.scoring.ScoringTask.TASK_TYPE);
    assertThat(ctx.getBean(TaskWorkers.class).isRunning()).isTrue();

    long id = engine.create("wiring", "NO_SUCH_TYPE", 0, java.util.Set.of());
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
    String state;
    while (!(state = jdbc.sql("SELECT state FROM analysis_task WHERE id = ?").param(id).query(String.class).single())
        .equals("FAILED_TERMINAL")) {
      assertThat(System.nanoTime()).as("worker did not claim, state " + state).isLessThan(deadline);
      Thread.sleep(50);
    }

    assertThat(ctx.getBean(org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler.class)
        .getScheduledThreadPoolExecutor().getCorePoolSize()).isGreaterThanOrEqualTo(4);

    List<String> crons = scheduled.getScheduledTasks().stream().map(ScheduledTask::getTask)
        .filter(CronTask.class::isInstance).map(t -> ((CronTask) t).getExpression()).toList();
    assertThat(crons).containsExactly("0 0 3 * * *");
  }
}
