import { useState, useEffect } from "react";
import { Link } from "react-router-dom";
import {
    Alert,
    Button,
    Content,
    ExpandableSection,
    Label,
    Modal,
    ModalBody,
    ModalFooter,
    ModalHeader,
    Split,
    SplitItem,
    Title,
} from "@patternfly/react-core";
import ExternalLinkAltIcon from "@patternfly/react-icons/dist/esm/icons/external-link-alt-icon";
import { AxiomMarkdown } from "./AxiomMarkdown";
import { InboxInputsTable } from "./InboxInputsTable";
import { DynamicFormRenderer } from "./DynamicFormRenderer";
import { type InboxItem, completeInboxItem } from "../config/api";

/**
 * Returns the display title of an inbox item: its human context title, or its action type.
 *
 * @param item the inbox item
 * @returns the title
 */
export function getInboxItemTitle(item: InboxItem): string {
    return item.humanContext?.title || item.actionType;
}

/**
 * Returns the markdown to show for an inbox item: the body when non-blank, otherwise the description.
 *
 * @param item the inbox item
 * @returns the markdown, or undefined when there is none
 */
function getBodyMarkdown(item: InboxItem): string | undefined {
    const ctx = item.humanContext;
    if (ctx?.body?.trim()) {
        return ctx.body;
    }
    return ctx?.description?.trim() ? ctx.description : undefined;
}

/**
 * Builds the initial response form values from an item's output schema defaults.
 *
 * @param item the inbox item
 * @returns the default values
 */
export function buildDefaultValues(item: InboxItem): Record<string, unknown> {
    const values: Record<string, unknown> = {};
    if (item.outputSchema?.fields) {
        for (const field of item.outputSchema.fields) {
            if (field.defaultValue !== undefined && field.defaultValue !== null) {
                values[field.name] = field.defaultValue;
            } else if (field.type === "boolean") {
                values[field.name] = false;
            }
        }
    }
    return values;
}

/** Props of {@link InboxItemResponseModal}. */
export interface InboxItemResponseModalProps {
    /** The item to respond to; the modal is closed when null. */
    item: InboxItem | null;
    /** Called when the modal is dismissed without completing the item. */
    onClose: () => void;
    /** Called after the item was completed successfully. */
    onCompleted: (item: InboxItem) => void;
}

/**
 * Shows an inbox item's context and a response form, and completes the item on submit.
 */
export function InboxItemResponseModal({ item, onClose, onCompleted }: InboxItemResponseModalProps) {
    const [formValues, setFormValues] = useState<Record<string, unknown>>({});
    const [formErrors, setFormErrors] = useState<Record<string, string>>({});
    const [submitting, setSubmitting] = useState(false);
    const [submitError, setSubmitError] = useState<string | null>(null);

    useEffect(() => {
        setFormValues(item ? buildDefaultValues(item) : {});
        setFormErrors({});
        setSubmitError(null);
    }, [item]);

    if (!item) {
        return null;
    }

    const validateForm = (): boolean => {
        const errors: Record<string, string> = {};
        if (!item.outputSchema) {
            const response = formValues["response"];
            if (!response || (typeof response === "string" && response.trim() === "")) {
                errors["response"] = "Response is required";
            }
        } else {
            for (const field of item.outputSchema.fields) {
                if (field.required) {
                    const value = formValues[field.name];
                    if (value === undefined || value === null || value === "") {
                        errors[field.name] = `${field.label} is required`;
                    }
                }
            }
        }
        setFormErrors(errors);
        return Object.keys(errors).length === 0;
    };

    const handleSubmit = () => {
        if (!validateForm()) return;
        setSubmitting(true);
        setSubmitError(null);
        completeInboxItem(item.id, formValues)
            .then(() => onCompleted(item))
            .catch((err) => setSubmitError(err.message || "Failed to submit response"))
            .finally(() => setSubmitting(false));
    };

    const body: string | undefined = getBodyMarkdown(item);

    return (
        <Modal isOpen onClose={onClose} variant="large">
            <ModalHeader title={getInboxItemTitle(item)} />
            <ModalBody>
                {body && (
                    <AxiomMarkdown style={{ marginBottom: "16px" }}>{body}</AxiomMarkdown>
                )}

                {item.humanContext?.references && item.humanContext.references.length > 0 && (
                    <div style={{ marginBottom: "16px" }}>
                        <Split hasGutter>
                            {item.humanContext.references.map((ref, i) => (
                                <SplitItem key={i}>
                                    <Button variant="link" isInline component="a" href={ref.url}
                                        target="_blank" icon={<ExternalLinkAltIcon />} iconPosition="end">
                                        {ref.label}
                                    </Button>
                                </SplitItem>
                            ))}
                        </Split>
                    </div>
                )}

                {item.humanContext?.details && item.humanContext.details.length > 0 && (
                    <ExpandableSection
                        toggleText={`Inputs (${item.humanContext.details.length})`}
                        style={{ marginBottom: "16px" }}
                    >
                        <InboxInputsTable details={item.humanContext.details} />
                    </ExpandableSection>
                )}

                <div style={{ marginBottom: "16px" }}>
                    <Split hasGutter>
                        <SplitItem>
                            <strong>Subject:</strong>{" "}
                            <Link to={`/subjects/${item.subjectId}`}>
                                {item.subjectName || `Subject #${item.subjectId}`}
                            </Link>
                        </SplitItem>
                        <SplitItem>
                            <strong>Action Type:</strong>{" "}
                            <Label isCompact color="orange">{item.actionType}</Label>
                        </SplitItem>
                        {item.workflowRunId != null && (
                            <SplitItem>
                                <strong>Run:</strong>{" "}
                                <Link to={`/runs/${item.workflowRunId}`}>
                                    {item.workflowName
                                        ? `${item.workflowName} #${item.workflowRunId}`
                                        : `Run #${item.workflowRunId}`}
                                </Link>
                            </SplitItem>
                        )}
                    </Split>
                </div>

                {item.input && (
                    <ExpandableSection toggleText="Input" style={{ marginBottom: "16px" }}>
                        <Content>
                            <pre style={{
                                whiteSpace: "pre-wrap",
                                wordBreak: "break-word",
                                fontSize: "0.9em",
                                background: "var(--pf-t--global--background--color--secondary--default)",
                                padding: "12px",
                                borderRadius: "4px",
                            }}>
                                {item.input}
                            </pre>
                        </Content>
                    </ExpandableSection>
                )}

                <Title headingLevel="h3" size="md" style={{ marginBottom: "8px" }}>
                    Your Response
                </Title>
                <DynamicFormRenderer
                    schema={item.outputSchema}
                    values={formValues}
                    onChange={setFormValues}
                    errors={formErrors}
                />

                {submitError && (
                    <Alert variant="danger" title="Submission failed" isInline style={{ marginTop: "16px" }}>
                        {submitError}
                    </Alert>
                )}
            </ModalBody>
            <ModalFooter>
                <Button variant="primary" onClick={handleSubmit} isLoading={submitting} isDisabled={submitting}>
                    Submit Response
                </Button>
                <Button variant="link" onClick={onClose} isDisabled={submitting}>
                    Cancel
                </Button>
            </ModalFooter>
        </Modal>
    );
}
