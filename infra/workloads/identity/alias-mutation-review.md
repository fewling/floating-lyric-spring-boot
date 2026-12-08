# Public activation blocker: post-signup email mutation

Decision: **NO-GO for public activation.** The staged CFN source remains reviewable,
but PreSignUp alone does not protect every way an email sign-in value can change.
This is a primary-document/source threat analysis, **not a demonstrated AWS exploit
or configured-issuer test**. No authenticated cloud API, real account, token or
paid service was used. Primary pages below were read on **2026-12-07 23:09 UTC**;
an independent project reviewer cross-checked the required-attribute distinction.

## Current source facts

The pool candidate selects `UsernameAttributes: [email]`,
`AutoVerifiedAttributes: [email]` and client `WriteAttributes: [email]`.
It neither sets an immutable standard-email schema nor configures
`AttributesRequireVerificationBeforeUpdate`. The sole configured hook is
`LambdaConfig.PreSignUp`. Runtime IAM is LogsOnly and has no Cognito admin
or catalogue permission. The injected stream component is not a deployable
no-argument composition. Source-only checks cannot turn those gaps into readiness.

## Provider evidence and its boundaries

1. **Email username is changeable.** AWS's username-attribute documentation
   permits replacing an email-based sign-in value and says a previously unused
   replacement becomes the new username (retrieved lines 237–245). The same page
   separately recommends marking email Required (271), and explains SignUp's
   automatic population of email from an email Username (276–284). Therefore
   `UsernameAttributes: [email]` does **not** by itself establish
   `Schema.Required: true`.
   [AWS user attributes](https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-settings-attributes.html).

2. **The candidate grants authenticated email modification.** The CFN client
   property describes `WriteAttributes` as attributes the authenticated user can
   set or modify (431–434). Omitting the property restores default write access,
   not an explicit deny. This source's email entry is not signup-only permission.
   [CFN UserPoolClient](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cognito-userpoolclient.html).
   The API definition independently describes the same capability and omission
   behavior (413–418).
   [CreateUserPoolClient](https://docs.aws.amazon.com/cognito-user-identity-pools/latest/APIReference/API_CreateUserPoolClient.html).

3. **No OAuth and narrow Lambda IAM do not close this path.** User-pools API
   authentication issues an access token with the reserved self-service scope
   `aws.cognito.signin.user.admin` (89–91).
   [Reserved API scope](https://docs.aws.amazon.com/cognito/latest/developerguide/cognito-user-pools-define-resource-servers.html).
   `UpdateUserAttributes` uses that signed-in user token and does not evaluate
   IAM policies for authorization (7–14). Thus a Lambda execution-role deny/absence
   of a Cognito grant is not a control over this separate token-authorized request.
   [UpdateUserAttributes API](https://docs.aws.amazon.com/cognito-user-identity-pools/latest/APIReference/API_UpdateUserAttributes.html).

4. **PreSignUp is not an attribute-update admission hook.** AWS's API-trigger
   table lists PreSignUp for SignUp (318), but attribute updates and verification
   list custom-message/email/SMS sender triggers (346–351), not PreSignUp.
   Existing guards cannot be claimed to run on that path.
   [API-to-trigger mapping](https://docs.aws.amazon.com/cognito/latest/developerguide/cognito-user-pools-working-with-lambda-triggers.html).

5. **Verification is not a legacy reservation decision.** AWS allows requiring
   verification before making a changed email active; otherwise update activation
   and verification behavior differ (38–44, 57–70).
   [Verification-before-update](https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-settings-email-phone-verification.html).
   It proves challenge completion, not an approved legacy-UID link, private
   reservation absence or trusted migration exception. Adding this setting alone
   would not resolve #322's identity-authority invariant.

6. **Removing writes is conditional, not a proven fix.** App clients must have
   write access to Required attributes, and clients cannot directly write
   `email_verified` (215–224).
   [App-client attribute permissions](https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-settings-client-apps.html).
   Explicit email exclusion in a non-required schema is a design candidate,
   not verified signup/update compatibility. It must be reviewed for every client
   and actual signup behavior. Omission/empty-default assumptions are not denial.
   Choosing immutable email instead would affect mapped IdP attributes, which AWS
   requires to remain mutable (65–69).
   [CFN schema mutability](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-cognito-userpool-schemaattribute.html).
   No immutable-schema, required-schema or federation policy is selected here.

## Source-derived threat path, not runtime evidence

A fresh account could first sign up with an unreserved email, authenticate through
USER_PASSWORD_AUTH, then request an email change to a legacy-reserved value that
has no conflicting Cognito account. The documented client permission and API
trigger mapping do not consult the private reservation catalogue. Whether a given
request immediately activates or first verifies does not supply legacy ownership
authority. Existing Cognito uniqueness protects its own directory, not imported
reservations absent from that directory.

## Safe admission recommendation

- Keep public activation **NO-GO** until an inventory-compatible, provider-enforced
  control protects post-signup email/alias changes as well as signup. A native UI
  restriction or server-only route is insufficient if direct user-token calls
  remain permitted.
- Preserve the staged templates as candidates; do not describe a permanent
  deny-all handler, missing catalogue permission or failed bootstrap as delivery
  of the requested working guard. Admin-only signup mode blocks new public
  self-signup, **not existing users' attribute updates**.
- Resolve required/mutable email, every app client's permissions, canonicalization,
  federation/recovery/admin paths and exact private authority together after the
  DAT-001 inventory gate. Do not use pool case flips/replacement as reconciliation.
- Under separately authorized synthetic execution, prove ordinary unreserved
  signup still works and a fresh account cannot acquire a reserved email through
  update/verification, alternate clients or direct SDK calls. Include real
  propagation, race/deadline and safe-denial evidence.
- Until then receipts report `NO_GO_ALIAS_MUTATION_UNRESOLVED`; nonempty review
  digest strings and structural transition checks cannot clear this known blocker.
