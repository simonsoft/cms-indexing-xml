/**
 * Copyright (C) 2009-2017 Simonsoft Nordic AB
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package se.simonsoft.cms.indexing.xml;

import static org.junit.Assert.assertTrue;

import java.io.IOException;

import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Named;

import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.client.solrj.SolrServerException;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import io.quarkus.test.common.DevServicesContext;

/** Only write to the services started for this test run. */
public abstract class MockableSvnDatasetTest {

	private DevServicesContext devServices;

	@Inject
	@Named("repositem")
	Instance<SolrClient> repositemClient;

	@Inject
	@Named("reposxml")
	Instance<SolrClient> reposxmlClient;

	protected SolrClient repositem;
	protected SolrClient reposxml;

	protected boolean usesSvnDataset() {
		return true;
	}

	@BeforeEach
	protected void requireManagedServices() {
		repositem = null;
		reposxml = null;
		requireManagedProperty("quarkus.solr.clients.reposxml.url");
		if (usesSvnDataset()) {
			requireManagedProperty("quarkus.solr.clients.repositem.url");
			requireManagedProperty("quarkus.svn.hostname");
			requireManagedProperty("quarkus.svn.port");
			// Creating either client pings its core, so check all endpoints first.
			repositem = repositemClient.get();
		}
		reposxml = reposxmlClient.get();
	}

	private void requireManagedProperty(String property) {
		String managed = devServices.devServicesProperties().get(property);
		assertTrue("No Dev Services-owned value for " + property, managed != null && !managed.isBlank());
		String configured = ConfigProvider.getConfig().getValue(property, String.class);
		assertTrue("Configured value differs from Dev Services for " + property, managed.equals(configured));
	}

	@AfterEach
	public void clearIndexes() throws SolrServerException, IOException {
		// JUnit also runs teardown when setup fails.
		if (reposxml == null) {
			return;
		}
		if (repositem != null) {
			repositem.deleteByQuery("*:*");
			repositem.commit();
		}
		reposxml.deleteByQuery("*:*");
		reposxml.commit();
	}
}
