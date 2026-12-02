package com.kce.kmrl.fleet;

import com.kce.kmrl.fleet.repository.AuditLedgerRepository;
import com.kce.kmrl.fleet.repository.TrainAssetRepository;
import com.kce.kmrl.fleet.service.DataInitializerService;
import com.kce.kmrl.fleet.service.NightYardEnforcer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

@SpringBootTest(properties = {
	"eureka.client.enabled=false",
	"eureka.client.register-with-eureka=false",
	"eureka.client.fetch-registry=false"
})
class FleetServiceApplicationTests {

	@MockBean
	private TrainAssetRepository trainAssetRepository;

	@MockBean
	private AuditLedgerRepository auditLedgerRepository;

	@MockBean
	private DataInitializerService dataInitializerService;

	@MockBean
	private NightYardEnforcer nightYardEnforcer;

	@Test
	void contextLoads() {
	}

}
