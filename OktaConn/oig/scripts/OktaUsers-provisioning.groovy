/*
 * OIG target-application provisioning transformation for Okta Users.
 * Fill only blank target fields from the beneficiary identity during create.
 * Values explicitly supplied on the provisioning form are preserved.
 */
if (binding.variables.containsKey("context") && context != null
        && context.operationType == "create" && context.beneficiary != null) {
    def beneficiary = context.beneficiary

    def fillIfBlank = { currentValue, identityAttribute ->
        if (currentValue == null || currentValue.toString().trim().isEmpty()) {
            def sourceValue = beneficiary.getAttribute(identityAttribute)
            return sourceValue == null ? currentValue : sourceValue
        }
        return currentValue
    }

    Okta_Login = fillIfBlank(Okta_Login, "User Login")
    First_Name = fillIfBlank(First_Name, "First Name")
    Last_Name = fillIfBlank(Last_Name, "Last Name")
    Email = fillIfBlank(Email, "Email")
    Department = fillIfBlank(Department, "Department")
    Title = fillIfBlank(Title, "Title")
}
