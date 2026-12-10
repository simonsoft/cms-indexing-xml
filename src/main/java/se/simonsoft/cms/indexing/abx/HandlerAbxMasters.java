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
package se.simonsoft.cms.indexing.abx;

import java.util.HashSet;
import java.util.Set;

import jakarta.inject.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import se.simonsoft.cms.item.CmsRepository;
import se.simonsoft.cms.item.indexing.IdStrategy;
import se.repos.indexing.IndexingDoc;
import se.repos.indexing.IndexingItemHandler;
import se.repos.indexing.item.HandlerPathinfo;
import se.repos.indexing.item.IndexingItemProgress;
import se.repos.indexing.item.HandlerProperties;
import se.simonsoft.cms.item.CmsItemId;
import se.simonsoft.cms.item.CmsItemPath;
import se.simonsoft.cms.item.RepoRevision;
import se.simonsoft.cms.item.impl.CmsItemIdArg;
import se.simonsoft.cms.item.events.change.CmsChangesetItem;
import se.simonsoft.cms.item.inspection.CmsChangesetReader;
import se.simonsoft.cms.item.inspection.CmsContentsReader;
import se.simonsoft.cms.item.properties.CmsItemProperties;

/**
 * Uses the abx.*Master properties, splitting on newline, to add fields rel_abx.*Master.
 */
public class HandlerAbxMasters extends HandlerAbxFolders {

	private static final Logger logger = LoggerFactory.getLogger(HandlerAbxMasters.class);

	private CmsChangesetReader changesetReader;

	private CmsContentsReader contentsReader;

	private static final String HOSTFIELD = "repohost";

	/**
	 * CMS-2034: Revision property declaring the operation of the commit, overriding the move / copy detection.
	 */
	static final String REVPROP_OPERATION = "cms:operation";
	static final String OPERATION_MOVE = "move";
	static final String OPERATION_COPY = "copy";

	/**
	 * CMS-2034: Property set by cms-transform, recording the source item of the transform.
	 */
	static final String TRANSFORM_BASE_FIELD = "prop_abx.TransformBase";

	/**
	 * @param idStrategy to fill the refid/relid field
	 */
	@Inject
	public HandlerAbxMasters(IdStrategy idStrategy) {
		super(idStrategy);
	}

	@Inject
	public void setCmsChangesetReader(CmsChangesetReader changesetReader) {
		this.changesetReader = changesetReader;
	}

	@Inject
	public void setCmsContentsReader(CmsContentsReader contentsReader) {
		this.contentsReader = contentsReader;
	}

	@Override
	public void handle(IndexingItemProgress progress) {

		logger.trace("handle(IndexItemProgress progress)");

		IndexingDoc fields = progress.getFields();
		String host = (String) fields.getFieldValue(HOSTFIELD);
		if (host == null) {
			throw new IllegalStateException("Depending on indexer that adds host field " + HOSTFIELD);
		}

		Set<CmsItemId> masterIds = new HashSet<CmsItemId>();
		String[] abxProperties = {"abx.ReleaseMaster", "abx.AuthorMaster", "abx.TranslationMaster"};
		for (String propertyName : abxProperties) {
			masterIds.addAll(handleAbxProperty(fields, host, propertyName));
		}

		for (CmsItemId masterId : masterIds) {
			fields.addField("rel_abx.Masters",
					masterId.getPegRev() == null ?
							idStrategy.getIdHead(masterId) :
							idStrategy.getId(masterId, new RepoRevision(masterId.getPegRev(), null)));
		}

		handleFolders(fields, "rel_abx.Masters_pathparents", masterIds);

		handleCommitPrevious(progress);
	}

	@Override
	public Set<Class<? extends IndexingItemHandler>> getDependencies() {
		return new HashSet<Class<? extends IndexingItemHandler>>() {private static final long serialVersionUID = 1L;{
			add(HandlerPathinfo.class);
			add(HandlerProperties.class);
		}};
	}

	/**
	 * Helper method for extracting master ids and adding them to a reference
	 * field. Assumes that the provided property is found in a field with the
	 * prefix "prop_".
	 *
	 * @param fields
	 * @param host
	 * @param propertyName name of the property field to copy master ref from
	 * @return
	 */
	protected Set<CmsItemId> handleAbxProperty(IndexingDoc fields, String host, String propertyName) {

		String fieldName = "prop_" + propertyName;
		String abxprop = (String) fields.getFieldValue(fieldName);
		Set<CmsItemId> result = new HashSet<CmsItemId>();

		String relationRevId;
		if (abxprop != null) {

			if (abxprop.length() != 0) {

				String propValueNormalized = "";
				for (String d : abxprop.split("\n")) {
					CmsItemIdArg itemId = new CmsItemIdArg(d);
					itemId.setHostname(host);

					// #886 Normalize the itemids in the indexed property.
					// Simply by parsing the id with latest cms-item (3.x).
					propValueNormalized = propValueNormalized.concat(itemId.getLogicalId()).concat("\n");

					relationRevId = itemId.getPegRev() != null ?
							idStrategy.getId(itemId, new RepoRevision(itemId.getPegRev(), null)) :
							idStrategy.getIdHead(itemId);

					fields.addField("rel_" + propertyName, relationRevId);

					// #1922: Ensure we have a relation to a commit revision.
					if (itemId.getPegRev() != null) {
						// Get the commit revision upTo id.getPegRev().
						RepoRevision commitRev = changesetReader.getChangedRevision(itemId.getRelPath(), itemId.getPegRev());
						if (commitRev != null) {
							String commitRevId = idStrategy.getId(itemId.withPegRev(null), commitRev);
							fields.addField("rel_commit_" + propertyName, commitRevId);
						}
					}

					result.add(itemId);
				}
				// #886 Overwrite the property field with normalized itemId(s).
				fields.setField(fieldName, propValueNormalized.trim());
			} else {
				logger.debug("{} property exists but is empty", propertyName);
			}
		}

		return result;
	}

	/**
	 * Handles commit relation fields for item history tracking via graph traversal.
	 * - rel_commit_previous: For all modifications except ADD (<= current-1)
	 * - rel_commit_previous_move: Includes ADD operations that are moves
	 * - rel_commit_previous_copy: Includes ADD operations that are moves and copies (move is a special case of copy) 
	 * 
	 * CMS-2034: The revprop cms:operation (move / copy) overrides the move / copy detection of ADD operations.
	 * An ADD without copy source is considered a move / copy of the abx:TransformBase item (cms-transform) when 
	 * the revprop is set.
	 *
	 * @param progress the indexing progress containing the current item
	 */
	private void handleCommitPrevious(IndexingItemProgress progress) {
		CmsChangesetItem item = progress.getItem();
		IndexingDoc fields = progress.getFields();
		CmsRepository repository = progress.getRepository();

		// Field rel_commit_previous: All modifications except ADD should use previous commit (<= current-1)
		if (!item.isAdd() && item.getPath() != null) {
			CmsItemPath itemPath = item.getPath();
			RepoRevision revision = progress.getRevision();
			RepoRevision previousCommitRev = changesetReader.getChangedRevision(itemPath, revision.getNumber() - 1);
			if (previousCommitRev != null) {
				CmsItemId itemId = new CmsItemIdArg(repository, itemPath).withPegRev(previousCommitRev.getNumber());
				String previousCommitRevId = idStrategy.getId(itemId.withPegRev(null), previousCommitRev);
				fields.addField("rel_commit_previous", previousCommitRevId);
				fields.addField("rel_commit_previous_move", previousCommitRevId);
				fields.addField("rel_commit_previous_copy", previousCommitRevId);
			}
			return;
		}

		CmsItemPath copyFromPath = null;
		RepoRevision copyFromRevision = null;
		boolean isMove = false;
		boolean isCopy = false;
		String operation = null;

		if (item.isCopy() || item.isMove()) {
			// Handle ADD operations: Copy / Move
			copyFromPath = item.getCopyFromPath();
			copyFromRevision = item.getCopyFromRevision();
			isMove = item.isMove();
			isCopy = item.isCopy();
			operation = getOperation(progress.getRevision());
		} else {
			// CMS-2034: ADD without copy source, e.g. cms-transform recording the source in abx:TransformBase.
			CmsItemId transformBase = getTransformBase(fields, repository);
			if (transformBase != null) {
				operation = getOperation(progress.getRevision());
				if (operation != null) {
					copyFromPath = transformBase.getRelPath();
					copyFromRevision = new RepoRevision(progress.getRevision().getNumber() - 1, null);
				}
			}
		}

		// CMS-2034: The revprop overrides the move / copy detection.
		if (operation != null) {
			isMove = OPERATION_MOVE.equals(operation);
			isCopy = OPERATION_COPY.equals(operation);
		}

		if (copyFromPath != null && copyFromRevision != null) {
			// Get the commit revision for the copy or move source
			RepoRevision previousCommitRev = changesetReader.getChangedRevision(copyFromPath, copyFromRevision.getNumber());
			if (previousCommitRev != null) {
				CmsItemId itemId = new CmsItemIdArg(repository, copyFromPath).withPegRev(previousCommitRev.getNumber());
				String previousCommitRevId = idStrategy.getId(itemId.withPegRev(null), previousCommitRev);
				if (isMove) {
					fields.addField("rel_commit_previous_move", previousCommitRevId);
					// Reasoning is that a history traversal that want to follow copy operations most likely also want to follow move.
					fields.addField("rel_commit_previous_copy", previousCommitRevId);
				}
				if (isCopy) {
					fields.addField("rel_commit_previous_copy", previousCommitRevId);
				}
			}
		}
	}

	/**
	 * @return the revprop cms:operation if set to a supported value (move / copy), otherwise null
	 */
	String getOperation(RepoRevision revision) {
		if (contentsReader == null || revision == null) {
			return null;
		}
		CmsItemProperties revprops = contentsReader.getRevisionProperties(revision);
		if (revprops == null) {
			return null;
		}
		String operation = revprops.getString(REVPROP_OPERATION);
		if (operation == null || operation.trim().isEmpty()) {
			return null;
		}
		operation = operation.trim().toLowerCase();
		if (OPERATION_MOVE.equals(operation) || OPERATION_COPY.equals(operation)) {
			return operation;
		}
		logger.warn("Unsupported value of revprop {} in revision {}: {}", REVPROP_OPERATION, revision.getNumber(), operation);
		return null;
	}

	/**
	 * @return the abx:TransformBase item if in the same repository, otherwise null
	 */
	private CmsItemId getTransformBase(IndexingDoc fields, CmsRepository repository) {
		String transformBase = (String) fields.getFieldValue(TRANSFORM_BASE_FIELD);
		if (transformBase == null || transformBase.trim().isEmpty()) {
			return null;
		}
		CmsItemIdArg id;
		try {
			id = new CmsItemIdArg(transformBase.trim());
		} catch (IllegalArgumentException e) {
			logger.warn("Ignoring invalid {}: {}", TRANSFORM_BASE_FIELD, transformBase, e);
			return null;
		}
		if (!repository.getPath().equals(id.getRepository().getPath())) {
			logger.warn("Ignoring {} in different repository: {}", TRANSFORM_BASE_FIELD, transformBase);
			return null;
		}
		return id;
	}
}
