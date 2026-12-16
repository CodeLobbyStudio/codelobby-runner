package pl.codelobby.runner.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import pl.codelobby.runner.core.AsyncSubmitCoordinator;
import pl.codelobby.runner.core.ExecutionQueue;

import static org.assertj.core.api.Assertions.assertThat;

class CapacityControllerTests {

    @Test
    void reportsWorkersAndADefaultGradeTimeBeforeAnyGradeWasMeasured() {
        var queue = new ExecutionQueue(6, 16);
        var controller = new CapacityController(queue,
                new StaticListableBeanFactory().getBeanProvider(AsyncSubmitCoordinator.class));
        var response = controller.capacity();
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody()).isEqualTo(new CapacityController.Capacity(6, 0, 0, 0, 0,
                CapacityController.DEFAULT_SECONDS_PER_GRADE, 0, 0.0));
    }
}
