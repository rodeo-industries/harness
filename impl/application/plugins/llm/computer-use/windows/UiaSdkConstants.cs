namespace CordisComputerUse;

/// <summary>
/// Official Windows SDK UI Automation (UIAutomationClient.idl / UIAutomationClient.h)
/// CLSID, COM interface IIDs, Control Pattern IDs, and Property IDs.
/// Linked into both CordisComputerUse and CordisComputerUse.Tests so every COM constant
/// used by UiaEngine is directly verified by unit tests.
/// </summary>
public static class UiaSdkConstants
{
    // ---- COM CLSID & Interface IIDs (UIAutomationClient.idl) ----

    public const string CUIAutomationClsid = "FF48DBA4-60EF-4201-AA87-54103EEF594E";
    public const string IUIAutomationIid = "30CBE57D-D9D0-452A-AB13-7AC5AC4825EE";
    public const string IUIAutomationConditionIid = "352FFBA8-0973-437C-A61F-F64CAFD81DF9";
    public const string IUIAutomationCacheRequestIid = "B32A92B5-BC25-4078-9C08-D7EE95C48E03";
    public const string IUIAutomationElementArrayIid = "14314595-B4BC-4055-95F2-58F2E42C9855";
    public const string IUIAutomationElementIid = "D22108AA-8AC5-49A5-837B-37BBB3D7591E";

    public const string IUIAutomationInvokePatternIid = "FB377FBE-8EA6-46D5-9C73-6499642D3059";
    public const string IUIAutomationValuePatternIid = "A94CD8B1-0844-4CD6-9D2D-640537AB39E9";
    public const string IUIAutomationTogglePatternIid = "94CF8058-9B8D-4AB9-8BFD-4CD0A33C8C70";
    public const string IUIAutomationSelectionItemPatternIid = "A8EFA66A-0FDA-421A-9194-38021F3578EA";
    public const string IUIAutomationExpandCollapsePatternIid = "619BE086-1F4E-4EE4-BAFA-210128738730";
    public const string IUIAutomationScrollPatternIid = "88F4D42A-E881-459D-A77C-73BBBB7E02DC";
    public const string IUIAutomationWindowPatternIid = "0FAEF453-9208-43EF-BBB2-3B485177864F";

    public static readonly Guid CUIAutomationGuid = new(CUIAutomationClsid);

    // ---- Control Pattern Identifiers (10000..10025) ----

    public const int UIA_InvokePatternId = 10000;
    public const int UIA_ValuePatternId = 10002;
    public const int UIA_ScrollPatternId = 10004;
    public const int UIA_ExpandCollapsePatternId = 10005;
    public const int UIA_WindowPatternId = 10009;
    public const int UIA_SelectionItemPatternId = 10010;
    public const int UIA_TogglePatternId = 10015;

    // ---- Property Identifiers (30000..30086) ----

    public const int UIA_BoundingRectanglePropertyId = 30001;
    public const int UIA_ControlTypePropertyId = 30003;
    public const int UIA_NamePropertyId = 30005;
    public const int UIA_HasKeyboardFocusPropertyId = 30008;
    public const int UIA_IsEnabledPropertyId = 30010;
    public const int UIA_AutomationIdPropertyId = 30011;
    public const int UIA_IsPasswordPropertyId = 30019;
    public const int UIA_IsOffscreenPropertyId = 30022;
    public const int UIA_IsExpandCollapsePatternAvailablePropertyId = 30028;
    public const int UIA_IsInvokePatternAvailablePropertyId = 30031;
    public const int UIA_IsScrollPatternAvailablePropertyId = 30034;
    public const int UIA_IsSelectionItemPatternAvailablePropertyId = 30036;
    public const int UIA_IsTogglePatternAvailablePropertyId = 30041;
    public const int UIA_IsValuePatternAvailablePropertyId = 30043;
    public const int UIA_IsWindowPatternAvailablePropertyId = 30044;
    public const int UIA_ValueValuePropertyId = 30045;
    public const int UIA_ToggleToggleStatePropertyId = 30086;

    // ---- TreeScope Enumeration Values (UIAutomationClient.idl) ----

    public const int TreeScope_None = 0;
    public const int TreeScope_Element = 1;
    public const int TreeScope_Children = 2;
    public const int TreeScope_Descendants = 4;
    public const int TreeScope_Parent = 8;
    public const int TreeScope_Ancestors = 16;
    public const int TreeScope_Subtree = TreeScope_Element | TreeScope_Children | TreeScope_Descendants; // 7
}
